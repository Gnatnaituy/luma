package app.luma.android.feature.stocks

import app.luma.android.core.l10n.Language
import app.luma.android.core.l10n.L10n
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 股票功能模型（契约 §4.3；移植 Mac 端 `Sources/Luma/StockService.swift` 的模型层）。
 *
 * 同步边界（协议 §5）：`stocks.watchlist` 记录只携带
 * providerCode/name/marketName/currency 四个元数据字段（id = canonical 代码）；
 * 行情快照与 K 线缓存一律不同步、不落 watchlist 文件，各端自行拉取。
 */
data class StockSymbol(
    val canonical: String,
    val providerCode: String,
    val marketName: String,
    val currency: String,
)

/** 单根 K 线/走势点；[date] 为提供方原始标签（"2025-12-10"、"20251209 0930" 等）。 */
data class StockPoint(
    val date: String,
    val close: Double,
    val open: Double? = null,
    val high: Double? = null,
    val low: Double? = null,
    val volume: Double? = null,
) {
    val hasOHLC: Boolean get() = open != null && high != null && low != null
}

/**
 * 行情快照（完整移植供 UI 用；仅元数据四字段参与同步）。
 * [fetchedAt] 为 epoch 秒；0.0 表示占位快照尚未拉到真实行情。
 */
data class StockSnapshot(
    val symbol: String,
    val providerCode: String,
    val name: String,
    val marketName: String,
    val currency: String,
    val price: Double,
    val change: Double,
    val changePercent: Double,
    val previousClose: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    val volume: Double,
    val quoteTime: String,
    val points: List<StockPoint>,
    val fetchedAt: Double,
    val totalMarketValue: Double? = null,
    val circulatingMarketValue: Double? = null,
    val priceEarningsRatio: Double? = null,
    val industry: String? = null,
) {
    val isRising: Boolean get() = change >= 0

    /** 日内振幅：(高-低)/昨收。 */
    val amplitudePercent: Double
        get() = if (previousClose == 0.0) 0.0 else (high - low) / previousClose * 100

    /** 开盘相对昨收涨跌。 */
    val openChangePercent: Double
        get() = if (previousClose == 0.0) 0.0 else (open - previousClose) / previousClose * 100

    /** 现价在日内高低区间中的位置（0–1）；高低相等视为无数据。 */
    val dayPosition: Double?
        get() {
            if (high <= low) return null
            return ((price - low) / (high - low)).coerceIn(0.0, 1.0)
        }

    val periodHigh: Double? get() = points.maxOfOrNull { it.close }
    val periodLow: Double? get() = points.minOfOrNull { it.close }

    /** 快照内走势区间的涨跌幅（来自 provider 拉取的近 30 根收盘）。 */
    val periodChangePercent: Double?
        get() {
            val first = points.firstOrNull()?.close ?: return null
            val last = points.lastOrNull()?.close ?: return null
            if (first == 0.0) return null
            return (last - first) / first * 100
        }
}

/** 东方财富基本面补充（总市值/流通市值/市盈率/行业）。 */
data class StockFundamentals(
    val totalMarketValue: Double?,
    val circulatingMarketValue: Double?,
    val priceEarningsRatio: Double?,
    val industry: String?,
)

/** 搜索建议条目（东方财富 suggest 接口）。 */
data class StockSearchResult(
    val symbol: String,
    val name: String,
    val market: String,
)

/**
 * 多周期走势（移植 Mac 端 `StockChartService.swift` 的周期表）。
 * raw 值与 Mac 端 rawValue 一致（仅用于本地缓存键，不参与同步）。
 */
enum class StockChartPeriod(val raw: String) {
    INTRADAY("intraday"),
    FIVE_DAY("fiveDay"),
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    ;

    /** 日/周/月画蜡烛图；分时/五日画折线。 */
    val isCandlestick: Boolean
        get() = this == DAILY || this == WEEKLY || this == MONTHLY

    companion object {
        val DEFAULT_SELECTION: StockChartPeriod = INTRADAY
    }
}

/** 涨跌配色（协议 §5 `stocks.colorTheme`，单例 id="default"）。 */
enum class StockColorTheme(val raw: String) {
    GREEN_UP_RED_DOWN("greenUpRedDown"),
    RED_UP_GREEN_DOWN("redUpGreenDown"),
    ;

    companion object {
        val DEFAULT = GREEN_UP_RED_DOWN
        fun fromRaw(raw: String): StockColorTheme? = entries.firstOrNull { it.raw == raw }
    }
}

/** 行情数据源（协议 §5 `stocks.dataSource`，单例 id="default"）。 */
enum class StockDataSource(val raw: String) {
    AUTOMATIC("automatic"),
    TENCENT("tencent"),
    EAST_MONEY("eastMoney"),
    SINA("sina"),
    ;

    companion object {
        val DEFAULT = AUTOMATIC
        fun fromRaw(raw: String): StockDataSource? = entries.firstOrNull { it.raw == raw }
    }
}

/**
 * 同步 watchlist 记录（协议 §5 `stocks.watchlist`）的本地形态：
 * symbol = canonical 代码（记录 id），其余四字段进 payload。
 */
@Serializable
data class StockWatchlistEntry(
    val symbol: String,
    val providerCode: String,
    val name: String,
    val marketName: String,
    val currency: String,
) {
    /** 零值快照占位：refreshAll 之前界面显示 0.00，属预期过渡态（与 Mac 端一致）。 */
    fun placeholderSnapshot(): StockSnapshot = StockSnapshot(
        symbol = symbol,
        providerCode = providerCode,
        name = name.ifEmpty { symbol },
        marketName = marketName,
        currency = currency,
        price = 0.0,
        change = 0.0,
        changePercent = 0.0,
        previousClose = 0.0,
        open = 0.0,
        high = 0.0,
        low = 0.0,
        volume = 0.0,
        quoteTime = "",
        points = emptyList(),
        fetchedAt = 0.0,
    )
}

/**
 * 行情/图表的展示格式化（纯函数，JVM 可测；对齐 Mac 端展示口径）。
 */
object StockFormat {

    /** 价格：2–3 位小数（3 位时去掉末位 0），与 Mac 的 fractionLength(2...3) 对齐。 */
    fun price(value: Double): String {
        var text = String.format(Locale.US, "%.3f", value)
        if (text.endsWith("0")) text = text.dropLast(1)
        return text
    }

    /** 带符号涨跌幅："+"1.23% / -0.45%。 */
    fun signedPercent(value: Double): String = String.format(Locale.US, "%+.2f%%", value)

    /** 带符号涨跌额："+"20.00 / -3.50。 */
    fun signedChange(value: Double): String = String.format(Locale.US, "%+.2f", value)

    /** 带符号涨跌组合："+20.00  +1.19%"。 */
    fun signedChangeAndPercent(change: Double, percent: Double): String =
        String.format(Locale.US, "%+.2f  %+.2f%%", change, percent)

    /** 不带符号的百分比："1.23%"。 */
    fun percent(value: Double): String = String.format(Locale.US, "%.2f%%", value)

    /** 市值：中文按 万/亿/万亿，英文按 K/M/B/T；前缀跟随币种（对齐 Mac formatMarketValue 阈值）。 */
    fun marketValue(value: Double?, currency: String): String {
        if (value == null) return "—"
        val prefix = when (currency) {
            "CNY" -> "¥"
            "HKD" -> "HK$"
            "USD" -> "$"
            else -> ""
        }
        if (L10n.language == Language.EN) {
            return when {
                value >= 1_000_000_000_000.0 ->
                    String.format(Locale.US, "%s%.2fT", prefix, value / 1_000_000_000_000.0)
                value >= 1_000_000_000.0 ->
                    String.format(Locale.US, "%s%.2fB", prefix, value / 1_000_000_000.0)
                value >= 1_000_000.0 ->
                    String.format(Locale.US, "%s%.2fM", prefix, value / 1_000_000.0)
                value >= 1_000.0 ->
                    String.format(Locale.US, "%s%.2fK", prefix, value / 1_000.0)
                else -> prefix + price(value)
            }
        }
        return when {
            value >= 1_000_000_000_000.0 ->
                String.format(Locale.US, "%s%.2f万亿", prefix, value / 1_000_000_000_000.0)
            value >= 100_000_000.0 ->
                String.format(Locale.US, "%s%.2f亿", prefix, value / 100_000_000.0)
            value >= 10_000.0 ->
                String.format(Locale.US, "%s%.2f万", prefix, value / 10_000.0)
            else -> prefix + price(value)
        }
    }

    /** 成交量的紧凑记法（中文 万/亿，英文 K/M/B；对齐 Mac compactName 量级口径）。 */
    fun compactVolume(value: Double): String {
        if (L10n.language != Language.EN) {
            return when {
                value >= 100_000_000.0 -> String.format(Locale.US, "%.2f亿", value / 100_000_000.0)
                value >= 10_000.0 -> String.format(Locale.US, "%.2f万", value / 10_000.0)
                else -> String.format(Locale.US, "%.0f", value)
            }
        }
        return when {
            value >= 1_000_000_000.0 -> String.format(Locale.US, "%.2fB", value / 1_000_000_000.0)
            value >= 1_000_000.0 -> String.format(Locale.US, "%.2fM", value / 1_000_000.0)
            value >= 1_000.0 -> String.format(Locale.US, "%.2fK", value / 1_000.0)
            else -> String.format(Locale.US, "%.0f", value)
        }
    }

    /** epoch 秒 → 本地时区短日期时间（Mac 端 formatted(date:numeric, time:shortened) 的简化版）。 */
    fun quoteTime(epochSeconds: Double): String {
        if (epochSeconds <= 0.0) return ""
        return try {
            val formatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
            val instant = Instant.ofEpochSecond(epochSeconds.toLong())
            formatter.format(instant.atZone(ZoneId.systemDefault()))
        } catch (e: Exception) {
            ""
        }
    }
}
