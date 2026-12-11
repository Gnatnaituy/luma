package app.luma.android.feature.stocks

import app.luma.android.core.l10n.L10n

/**
 * 股票代码解析（契约 §4.3；逐行移植 Mac 端 `StockSymbolParser`，规则与错误文案一致）。
 *
 * - 6 位纯数字：前缀 5/6/9 → 沪市（.SS / sh），否则深市（.SZ / sz）；
 * - `xxx.SS`/`xxx.SH`/`xxx.SZ`：6 位数字；`xxx.HK`：1–5 位数字补零到 5；
 * - US：`^[A-Z][A-Z0-9.-]{0,11}(\.US)?$`，可带 `.US` 后缀。
 */
sealed interface StockSymbolError {
    /** 空输入。 */
    data object Empty : StockSymbolError

    /** 无法识别的输入，回显（大写化后的）原文。 */
    data class Unsupported(val value: String) : StockSymbolError

    val message: String
        get() = when (this) {
            is Empty -> L10n.t(zh = "请输入股票代码", en = "Enter a stock symbol")
            is Unsupported -> L10n.t(
                zh = "无法识别“$value”，示例：AAPL、600115.SS、002594.SZ、0700.HK",
                en = "Cannot recognize “$value”. Examples: AAPL, 600115.SS, 002594.SZ, 0700.HK",
            )
        }
}

/** 代码解析失败；[error] 保留分支信息（[StockSymbolError]），message 已本地化。 */
class StockSymbolException(val error: StockSymbolError) : Exception(error.message)

object StockSymbolParser {

    private val usPattern = Regex("^[A-Z][A-Z0-9.-]{0,11}(\\.US)?$")

    fun parse(input: String): StockSymbol {
        val value = input.trim().uppercase()
        if (value.isEmpty()) throw StockSymbolException(StockSymbolError.Empty)

        // 带后缀形态：与 Mac 一致，仅在点号两侧均有内容时进入（Kotlin split 保留空段，
        // 需显式排除，保证 ".HK"、"600115." 这类输入走兜底分支）。
        val parts = value.split(".", limit = 2)
        if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty() && parts[0].all { it.isDigit() }) {
            val code = parts[0]
            when (parts[1]) {
                "SS", "SH" -> {
                    requireSixDigits(code, value)
                    return StockSymbol(
                        canonical = "$code.SS",
                        providerCode = "sh$code",
                        marketName = MARKET_SHANGHAI,
                        currency = "CNY",
                    )
                }
                "SZ" -> {
                    requireSixDigits(code, value)
                    return StockSymbol(
                        canonical = "$code.SZ",
                        providerCode = "sz$code",
                        marketName = MARKET_SHENZHEN,
                        currency = "CNY",
                    )
                }
                "HK" -> {
                    if (code.length !in 1..5) throw unsupported(value)
                    val padded = "0".repeat(5 - code.length) + code
                    return StockSymbol(
                        canonical = "$padded.HK",
                        providerCode = "hk$padded",
                        marketName = MARKET_HONGKONG,
                        currency = "HKD",
                    )
                }
                else -> throw unsupported(value)
            }
        }

        if (value.length == 6 && value.all { it.isDigit() }) {
            val isShanghai = value.startsWith("5") || value.startsWith("6") || value.startsWith("9")
            return if (isShanghai) {
                StockSymbol("$value.SS", "sh$value", MARKET_SHANGHAI, "CNY")
            } else {
                StockSymbol("$value.SZ", "sz$value", MARKET_SHENZHEN, "CNY")
            }
        }

        if (usPattern.matches(value)) {
            val symbol = if (value.endsWith(".US")) value.dropLast(3) else value
            return StockSymbol(symbol, "us$symbol", MARKET_UNITED_STATES, "USD")
        }

        throw unsupported(value)
    }

    fun parseOrNull(input: String): StockSymbol? = try {
        parse(input)
    } catch (e: StockSymbolException) {
        null
    }

    private fun requireSixDigits(code: String, value: String) {
        if (code.length != 6) throw unsupported(value)
    }

    private fun unsupported(value: String) = StockSymbolException(StockSymbolError.Unsupported(value))

    /** 市场名与 Mac 端一致使用中文常量（同步 payload 与 Sina 分支判断依赖这些值）。 */
    const val MARKET_SHANGHAI = "上海"
    const val MARKET_SHENZHEN = "深圳"
    const val MARKET_HONGKONG = "香港"
    const val MARKET_UNITED_STATES = "美国"
}
