package app.luma.android.feature.calendar

import app.luma.android.core.l10n.L10n
import app.luma.android.core.l10n.Language
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.floor

/**
 * 日历静态数据与算法（移植 Mac 端 `Sources/Luma/CalendarService.swift` 的 LumaCalendarData）。
 *
 * - 节气：2000–2099 系数表 + 2025/2026 pinned 表，与 Mac 完全一致；
 * - 节假日/调休：2025–2026 法定安排表（官方只读，未排期年份不假装知道）；
 * - 农历：生产走 [LunarTableLookup]（1900–2100 农历年表，与 Mac `Calendar(.chinese)` 逐日一致），
 *   JVM 单测通过 [installLunarLookupForTesting] 注入已知农历表假实现；
 * - 星期表头/周起点：与 Mac 一致，周一开头（Mac Calendar.firstWeekday = 2）。
 *
 * 所有时刻以 epoch 毫秒（Long）参与计算；事件模型内部另用 epoch 秒（Double，同步协议单位）。
 */
enum class CalendarHolidayKind { HOLIDAY, WORKDAY }

data class CalendarHoliday(val name: String, val kind: CalendarHolidayKind)

/** 农历组件：月（1–12）、日（1–30）、是否闰月。 */
data class LunarComponents(val month: Int, val day: Int, val isLeapMonth: Boolean)

/** 农历查询注入点：生产实现为 [LunarTableLookup]，JVM 测试用已知日期表。 */
fun interface LunarLookup {
    fun componentsAt(epochMillis: Long): LunarComponents?
}

/**
 * 生产农历实现：1900–2100 农历年表，与 Mac 端 `Calendar(identifier: .chinese)` 逐日一致。
 *
 * 不用 `android.icu.util.ChineseCalendar`：ICU 与 Apple 历法在若干边界年份相差一天
 * （例如 2027 年春节 ICU 算作 2 月 7 日，而 Apple / 官方历法是 2 月 6 日；2030、2018 等同年）。
 *
 * 每年一个位图（与常见 lunarInfo 编码一致）：
 * - 低 4 位：闰月月份（0 表示无闰月）；
 * - bit 16：闰月是否 30 天；
 * - bit (16 - m)：农历第 m 个月（m = 1..12）是否 30 天，否则 29 天。
 */
object LunarTableLookup : LunarLookup {
    /** 1900-01-31（农历 1900 年正月初一）对应的 epoch day。 */
    private const val BASE_EPOCH_DAY = -25537L

    /** 农历 1900–2100 年表（共 201 年，与 Mac 端 Apple 中国农历历法逐日核对）。 */
    private val lunarInfo = longArrayOf(
        0x4bd8, 0x4ae0, 0xa570, 0x54d5, 0xd260, 0xd950, 0x16554, 0x56a0,
        0x9ad0, 0x55d2, 0x4ae0, 0xa5b6, 0xa4d0, 0xd250, 0x1d295, 0xb550,
        0x56a0, 0xada2, 0x95b0, 0x14977, 0x49b0, 0xa4b0, 0xb4b5, 0x6a50,
        0x6d40, 0x1ab54, 0x2b60, 0x9570, 0x52f2, 0x4970, 0x6566, 0xd4a0,
        0xea50, 0x16a95, 0x5ad0, 0x2b60, 0x186e3, 0x92e0, 0x1c8d7, 0xc950,
        0xd4a0, 0x1d8a6, 0xb550, 0x56a0, 0x1a5b4, 0x25d0, 0x92d0, 0xd2b2,
        0xa950, 0xb557, 0x6ca0, 0xb550, 0x15355, 0x4da0, 0xa5b0, 0x14573,
        0x52b0, 0xa9a8, 0xe950, 0x6aa0, 0xaea6, 0xab50, 0x4b60, 0xaae4,
        0xa570, 0x5260, 0xf263, 0xd950, 0x5b57, 0x56a0, 0x96d0, 0x4dd5,
        0x4ad0, 0xa4d0, 0xd4d4, 0xd250, 0xd558, 0xb540, 0xb6a0, 0x195a6,
        0x95b0, 0x49b0, 0xa974, 0xa4b0, 0xb27a, 0x6a50, 0x6d40, 0xaf46,
        0xab60, 0x9570, 0x4af5, 0x4970, 0x64b0, 0x74a3, 0xea50, 0x6b58,
        0x5ac0, 0xab60, 0x96d5, 0x92e0, 0xc960, 0xd954, 0xd4a0, 0xda50,
        0x7552, 0x56a0, 0xabb7, 0x25d0, 0x92d0, 0xcab5, 0xa950, 0xb4a0,
        0xbaa4, 0xad50, 0x55d9, 0x4ba0, 0xa5b0, 0x15176, 0x52b0, 0xa930,
        0x7954, 0x6aa0, 0xad50, 0x5b52, 0x4b60, 0xa6e6, 0xa4e0, 0xd260,
        0xea65, 0xd530, 0x5aa0, 0x76a3, 0x96d0, 0x4afb, 0x4ad0, 0xa4d0,
        0x1d0b6, 0xd250, 0xd520, 0xdd45, 0xb5a0, 0x56d0, 0x55b2, 0x49b0,
        0xa577, 0xa4b0, 0xaa50, 0x1b255, 0x6d20, 0xada0, 0x14b63, 0x9370,
        0x49f8, 0x4970, 0x64b0, 0x168a6, 0xea50, 0x6b20, 0x1a6c4, 0xaae0,
        0x92e0, 0xd2e3, 0xc960, 0xd557, 0xd4a0, 0xda50, 0x5d55, 0x56a0,
        0xa6d0, 0x55d4, 0x52d0, 0xa9b8, 0xa950, 0xb4a0, 0xb6a6, 0xad50,
        0x55a0, 0xaba4, 0xa5b0, 0x52b0, 0xb273, 0x6930, 0x7337, 0x6aa0,
        0xad50, 0x14b55, 0x4b60, 0xa570, 0x54e4, 0xd160, 0xe968, 0xd520,
        0xdaa0, 0x16aa6, 0x56d0, 0x4ae0, 0xa9d4, 0xa4d0, 0xd150, 0xf252,
        0xd520,
    )

    override fun componentsAt(epochMillis: Long): LunarComponents? {
        val epochDay = Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .toEpochDay()
        var remaining = epochDay - BASE_EPOCH_DAY
        if (remaining < 0) return null

        var info = 0L
        for (candidate in lunarInfo) {
            val days = yearDays(candidate)
            if (remaining < days) {
                info = candidate
                break
            }
            remaining -= days
        }
        if (info == 0L) return null

        val leapMonth = (info and 0xFL).toInt()
        var month = 1
        var isLeap = false
        while (month <= 12) {
            val days = monthDays(info, month, isLeap)
            if (remaining < days) {
                return LunarComponents(month, remaining.toInt() + 1, isLeap)
            }
            remaining -= days
            when {
                isLeap -> {
                    isLeap = false
                    month++
                }
                month == leapMonth -> isLeap = true
                else -> month++
            }
        }
        return null
    }

    private fun yearDays(info: Long): Long {
        var total = 0L
        for (month in 1..12) {
            total += if (info and (0x10000L shr month) != 0L) 30 else 29
        }
        if ((info and 0xFL) != 0L) {
            total += if (info and 0x10000L != 0L) 30 else 29
        }
        return total
    }

    private fun monthDays(info: Long, month: Int, isLeap: Boolean): Long {
        val thirtyDays = if (isLeap) {
            info and 0x10000L != 0L
        } else {
            info and (0x10000L shr month) != 0L
        }
        return if (thirtyDays) 30 else 29
    }
}

/** 月历格子里的一天（对齐 Mac 的 LumaCalendarDay）。 */
data class CalendarDay(
    /** 当天 0 点的 epoch 毫秒。 */
    val date: Long,
    val dayNumber: Int,
    val isInDisplayedMonth: Boolean,
    val isToday: Boolean,
    val isWeekend: Boolean,
    val lunarText: String,
    /** 原始中文名（公历/农历传统节日）。 */
    val festival: String?,
    /** 原始中文名（二十四节气）。 */
    val solarTerm: String?,
    val holiday: CalendarHoliday?,
) {
    /** 角标优先级与 Mac 一致：调休班 → 节假日名 → 节日名，均经 [CalendarData.localizedName] 本地化。 */
    val label: String?
        get() {
            val dayHoliday = holiday
            if (dayHoliday != null && dayHoliday.kind == CalendarHolidayKind.WORKDAY) {
                return L10n.t(zh = "班", en = "Work")
            }
            return (dayHoliday?.name ?: festival)?.let(CalendarData::localizedName)
        }

    /** 小圆点角标文案：节气优先，其次 label。 */
    val marker: String?
        get() = solarTerm?.let(CalendarData::localizedName) ?: label
}

object CalendarData {

    /** 农历查询后门：生产恒用 [LunarTableLookup]，JVM 测试注入已知表。 */
    @Volatile
    internal var lunarLookup: LunarLookup = LunarTableLookup

    /** 测试专用：注入假农历表；传 null 恢复生产实现。 */
    fun installLunarLookupForTesting(lookup: LunarLookup?) {
        lunarLookup = lookup ?: LunarTableLookup
    }

    private val lunarMonthNames = listOf(
        "正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊",
    )

    private val lunarDayNames = listOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    private val solarFestivalNames: Map<String, String> = mapOf(
        "01-01" to "元旦",
        "02-14" to "情人节",
        "03-08" to "妇女节",
        "04-01" to "愚人节",
        "05-01" to "劳动节",
        "06-01" to "儿童节",
        "07-01" to "建党节",
        "08-01" to "建军节",
        "09-10" to "教师节",
        "10-01" to "国庆节",
        "12-24" to "平安夜",
        "12-25" to "圣诞节",
    )

    val solarTermNames = listOf(
        "小寒", "大寒", "立春", "雨水", "惊蛰", "春分", "清明", "谷雨",
        "立夏", "小满", "芒种", "夏至", "小暑", "大暑", "立秋", "处暑",
        "白露", "秋分", "寒露", "霜降", "立冬", "小雪", "大雪", "冬至",
    )

    /** 当前与上一年 pinned，保证显示结果稳定；其余年份用 21 世纪通式。 */
    private val pinnedSolarTermDays: Map<Int, List<Int>> = mapOf(
        2025 to listOf(
            5, 20, 3, 18, 5, 20, 4, 20, 5, 21, 5, 21, 7, 22, 7, 23, 7, 23, 8, 23, 7, 22, 7, 21,
        ),
        2026 to listOf(
            5, 20, 4, 19, 5, 20, 5, 20, 5, 21, 5, 21, 7, 23, 7, 23, 7, 23, 8, 23, 7, 22, 7, 22,
        ),
    )

    private val solarTermCoefficients = listOf(
        5.4055, 20.12, 3.87, 18.73, 5.63, 20.646, 4.81, 20.1,
        5.52, 21.04, 5.678, 21.37, 7.108, 22.83, 7.5, 23.13,
        7.646, 23.042, 8.318, 23.438, 7.438, 22.36, 7.18, 22.6,
    )

    /** 2025–2026 法定节假日 + 调休（国务院通知，只读；未排期年份不展示调休）。 */
    val officialSchedule: Map<String, CalendarHoliday> = buildMap {
        fun add(date: String, name: String, kind: CalendarHolidayKind) {
            put(date, CalendarHoliday(name, kind))
        }

        fun addRange(start: String, end: String, name: String, kind: CalendarHolidayKind) {
            var date = LocalDate.parse(start)
            val last = LocalDate.parse(end)
            while (!date.isAfter(last)) {
                add(date.toString(), name, kind)
                date = date.plusDays(1)
            }
        }

        add("2025-01-01", "元旦", CalendarHolidayKind.HOLIDAY)
        addRange("2025-01-28", "2025-02-04", "春节", CalendarHolidayKind.HOLIDAY)
        add("2025-01-26", "春节调休", CalendarHolidayKind.WORKDAY)
        add("2025-02-08", "春节调休", CalendarHolidayKind.WORKDAY)
        addRange("2025-04-04", "2025-04-06", "清明节", CalendarHolidayKind.HOLIDAY)
        addRange("2025-05-01", "2025-05-05", "劳动节", CalendarHolidayKind.HOLIDAY)
        add("2025-04-27", "劳动节调休", CalendarHolidayKind.WORKDAY)
        addRange("2025-05-31", "2025-06-02", "端午节", CalendarHolidayKind.HOLIDAY)
        addRange("2025-10-01", "2025-10-08", "国庆节、中秋节", CalendarHolidayKind.HOLIDAY)
        add("2025-09-28", "国庆节调休", CalendarHolidayKind.WORKDAY)
        add("2025-10-11", "国庆节调休", CalendarHolidayKind.WORKDAY)

        addRange("2026-01-01", "2026-01-03", "元旦", CalendarHolidayKind.HOLIDAY)
        add("2026-01-04", "元旦调休", CalendarHolidayKind.WORKDAY)
        addRange("2026-02-15", "2026-02-23", "春节", CalendarHolidayKind.HOLIDAY)
        add("2026-02-14", "春节调休", CalendarHolidayKind.WORKDAY)
        add("2026-02-28", "春节调休", CalendarHolidayKind.WORKDAY)
        addRange("2026-04-04", "2026-04-06", "清明节", CalendarHolidayKind.HOLIDAY)
        addRange("2026-05-01", "2026-05-05", "劳动节", CalendarHolidayKind.HOLIDAY)
        add("2026-05-09", "劳动节调休", CalendarHolidayKind.WORKDAY)
        addRange("2026-06-19", "2026-06-21", "端午节", CalendarHolidayKind.HOLIDAY)
        addRange("2026-09-25", "2026-09-27", "中秋节", CalendarHolidayKind.HOLIDAY)
        addRange("2026-10-01", "2026-10-07", "国庆节", CalendarHolidayKind.HOLIDAY)
        add("2026-09-20", "国庆节调休", CalendarHolidayKind.WORKDAY)
        add("2026-10-10", "国庆节调休", CalendarHolidayKind.WORKDAY)
    }

    /** 与 Mac 英文名对照表一致（localizedName 的数据源）。 */
    private val englishNames: Map<String, String> = mapOf(
        "元旦" to "New Year's Day",
        "情人节" to "Valentine's Day",
        "妇女节" to "Women's Day",
        "愚人节" to "April Fools' Day",
        "劳动节" to "Labor Day",
        "儿童节" to "Children's Day",
        "建党节" to "CPC Founding Day",
        "建军节" to "Army Day",
        "教师节" to "Teachers' Day",
        "国庆节" to "National Day",
        "平安夜" to "Christmas Eve",
        "圣诞节" to "Christmas Day",
        "春节" to "Spring Festival",
        "元宵节" to "Lantern Festival",
        "端午节" to "Dragon Boat Festival",
        "七夕" to "Qixi Festival",
        "中秋节" to "Mid-Autumn Festival",
        "重阳节" to "Double Ninth Festival",
        "腊八节" to "Laba Festival",
        "小年" to "Little New Year",
        "除夕" to "Lunar New Year's Eve",
        "清明节" to "Qingming Festival",
        "春节调休" to "Spring Festival Workday",
        "元旦调休" to "New Year Workday",
        "劳动节调休" to "Labor Day Workday",
        "国庆节调休" to "National Day Workday",
        "国庆节、中秋节" to "National Day & Mid-Autumn Festival",
        "小寒" to "Minor Cold",
        "大寒" to "Major Cold",
        "立春" to "Start of Spring",
        "雨水" to "Rain Water",
        "惊蛰" to "Awakening of Insects",
        "春分" to "Spring Equinox",
        "清明" to "Clear and Bright",
        "谷雨" to "Grain Rain",
        "立夏" to "Start of Summer",
        "小满" to "Grain Full",
        "芒种" to "Grain in Ear",
        "夏至" to "Summer Solstice",
        "小暑" to "Minor Heat",
        "大暑" to "Major Heat",
        "立秋" to "Start of Autumn",
        "处暑" to "End of Heat",
        "白露" to "White Dew",
        "秋分" to "Autumn Equinox",
        "寒露" to "Cold Dew",
        "霜降" to "Frost's Descent",
        "立冬" to "Start of Winter",
        "小雪" to "Minor Snow",
        "大雪" to "Major Snow",
        "冬至" to "Winter Solstice",
    )

    // ---- 基础日期工具（对齐 Mac solarCalendar：周一开头、跟随系统时区） ----

    private fun zone(): ZoneId = ZoneId.systemDefault()

    private fun localDate(millis: Long): LocalDate =
        Instant.ofEpochMilli(millis).atZone(zone()).toLocalDate()

    private fun millisOf(date: LocalDate): Long =
        date.atStartOfDay(zone()).toInstant().toEpochMilli()

    /** 当天 0 点（epoch 毫秒）。 */
    fun startOfDay(millis: Long): Long = millisOf(localDate(millis))

    /** 当月 1 号 0 点。 */
    fun startOfMonth(millis: Long): Long = millisOf(YearMonth.from(localDate(millis)).atDay(1))

    /** 当年 1 月 1 日 0 点。 */
    fun startOfYear(millis: Long): Long = millisOf(LocalDate.of(localDate(millis).year, 1, 1))

    /** 周一开头的一周第一天 0 点。 */
    fun startOfWeek(millis: Long): Long {
        val date = localDate(millis)
        val weekdayOffset = (date.dayOfWeek.value - 1) % 7
        return millisOf(date.minusDays(weekdayOffset.toLong()))
    }

    /** 月份平移 [value] 个月（从当月 1 号起算）。 */
    fun addingMonths(value: Int, dateMillis: Long): Long =
        millisOf(YearMonth.from(localDate(dateMillis)).plusMonths(value.toLong()).atDay(1))

    /** 年份平移 [value] 年（从当年 1 月 1 日起算）。 */
    fun addingYears(value: Int, dateMillis: Long): Long {
        val date = localDate(dateMillis)
        return millisOf(LocalDate.of(date.year + value, 1, 1))
    }

    /** 周平移 [value] 周（按日历日计算，DST 切换不偏移）。 */
    fun addingWeeks(value: Int, dateMillis: Long): Long =
        millisOf(localDate(dateMillis).plusWeeks(value.toLong()))

    fun isSameMonth(lhs: Long, rhs: Long): Boolean =
        YearMonth.from(localDate(lhs)) == YearMonth.from(localDate(rhs))

    /** 周表头（周一开头，与 Mac weekdaySymbols 一致）。 */
    val weekdaySymbols: List<String>
        get() = if (L10n.language == Language.EN) {
            listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        } else {
            listOf("一", "二", "三", "四", "五", "六", "日")
        }

    // ---- 日期文案 ----

    fun monthTitle(millis: Long): String {
        val date = localDate(millis)
        return if (L10n.language == Language.EN) {
            date.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH))
        } else {
            "${date.year}年${date.monthValue}月"
        }
    }

    fun yearTitle(millis: Long): String {
        val year = localDate(millis).year.toString()
        return if (L10n.language == Language.EN) year else "${year}年"
    }

    /** 周视图标题：显示当前周的日期范围，跨月补月份、跨年补年份。 */
    fun weekTitle(millis: Long): String {
        val start = localDate(startOfWeek(millis))
        val end = start.plusDays(6)
        if (L10n.language == Language.EN) {
            val startFormatter = DateTimeFormatter.ofPattern(if (start.year == end.year) "MMM d" else "MMM d, yyyy", Locale.ENGLISH)
            val endFormatter = DateTimeFormatter.ofPattern(if (start.year == end.year) "d, yyyy" else "MMM d, yyyy", Locale.ENGLISH)
            return "${start.format(startFormatter)} – ${end.format(endFormatter)}"
        }
        val startText = "${start.year}年${start.monthValue}月${start.dayOfMonth}日"
        if (start.year == end.year) {
            if (start.month == end.month) {
                return "$startText – ${end.dayOfMonth}日"
            }
            return "$startText – ${end.monthValue}月${end.dayOfMonth}日"
        }
        return "$startText – ${end.year}年${end.monthValue}月${end.dayOfMonth}日"
    }

    fun fullDateText(millis: Long): String {
        val date = localDate(millis)
        return if (L10n.language == Language.EN) {
            date.format(
                DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(Locale.ENGLISH),
            )
        } else {
            "${date.year}年${date.monthValue}月${date.dayOfMonth}日 星期${weekdaySymbols[date.dayOfWeek.value - 1]}"
        }
    }

    /** 事件列表里的时刻文本：跟随系统本地化短时刻格式。 */
    fun timeText(millis: Long): String {
        val formatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
            .withLocale(if (L10n.language == Language.EN) Locale.ENGLISH else Locale.CHINA)
        return Instant.ofEpochMilli(millis).atZone(zone()).format(formatter)
    }

    /** 通知正文里的「月日 + 时刻」，中文习惯不带年份。 */
    fun shortDateTimeText(millis: Long): String {
        val pattern = if (L10n.language == Language.EN) "MMM d, h:mm a" else "M月d日 HH:mm"
        val locale = if (L10n.language == Language.EN) Locale.ENGLISH else Locale.CHINA
        return Instant.ofEpochMilli(millis).atZone(zone())
            .format(DateTimeFormatter.ofPattern(pattern, locale))
    }

    /** 指定日的 hour:minute 时刻（epoch 毫秒）。 */
    fun date(onDay: Long, hour: Int, minute: Int): Long {
        val date = localDate(onDay)
        return date.atTime(hour, minute).atZone(zone()).toInstant().toEpochMilli()
    }

    /** 取时刻里的 (hour, minute)。 */
    fun hourMinute(millis: Long): Pair<Int, Int> {
        val parts = Instant.ofEpochMilli(millis).atZone(zone())
        return parts.hour to parts.minute
    }

    /** 把时间选择器里的时刻拼到日历选中的日期上。 */
    fun combining(day: Long, time: Long): Long {
        val timeParts = Instant.ofEpochMilli(time).atZone(zone())
        return date(onDay = day, hour = timeParts.hour, minute = timeParts.minute)
    }

    /** 新建事件的默认时间：今天取下一个整点，其他日期取上午 9 点；23 点后取当天最后一分钟兜底。 */
    fun defaultEventTime(forDay: Long, now: Long = System.currentTimeMillis()): Long {
        if (localDate(forDay) != localDate(now)) {
            return date(onDay = forDay, hour = 9, minute = 0)
        }
        val hour = Instant.ofEpochMilli(now).atZone(zone()).hour
        if (hour >= 23) {
            return date(onDay = forDay, hour = 23, minute = 59)
        }
        return date(onDay = forDay, hour = hour + 1, minute = 0)
    }

    // ---- 月/周网格 ----

    /**
     * 月视图网格：7 列、周一开头、补齐整周；首尾夹带上下月日期（与 Mac monthDays 一致）。
     */
    fun monthDays(containing: Long, today: Long = System.currentTimeMillis()): List<CalendarDay> {
        val monthStart = YearMonth.from(localDate(containing)).atDay(1)
        val leadingDays = (monthStart.dayOfWeek.value - 1) % 7
        val cellCount = leadingDays + monthStart.lengthOfMonth()
        val trailingDays = (7 - cellCount % 7) % 7
        val totalDays = cellCount + trailingDays
        val normalizedToday = startOfDay(today)

        return (0 until totalDays).map { index ->
            val cellDate = monthStart.plusDays((index - leadingDays).toLong())
            makeDay(
                date = millisOf(cellDate),
                today = normalizedToday,
                isInDisplayedMonth = cellDate.year == monthStart.year && cellDate.month == monthStart.month,
            )
        }
    }

    /** 周视图固定从周一开始，与月视图的星期表头保持一致。 */
    fun weekDays(containing: Long, today: Long = System.currentTimeMillis()): List<CalendarDay> {
        val weekStart = localDate(startOfWeek(containing))
        val normalizedToday = startOfDay(today)
        return (0 until 7).map { offset ->
            makeDay(
                date = millisOf(weekStart.plusDays(offset.toLong())),
                today = normalizedToday,
                isInDisplayedMonth = true,
            )
        }
    }

    private fun makeDay(date: Long, today: Long, isInDisplayedMonth: Boolean): CalendarDay {
        val localDate = localDate(date)
        return CalendarDay(
            date = date,
            dayNumber = localDate.dayOfMonth,
            isInDisplayedMonth = isInDisplayedMonth,
            isToday = date == today,
            isWeekend = localDate.dayOfWeek == DayOfWeek.SATURDAY || localDate.dayOfWeek == DayOfWeek.SUNDAY,
            lunarText = lunarText(date),
            festival = festival(date),
            solarTerm = solarTerm(date),
            holiday = holidayInfo(date),
        )
    }

    // ---- 农历 / 节日 / 节气 / 节假日 ----

    fun lunarText(millis: Long): String {
        val components = lunarLookup.componentsAt(millis) ?: return ""
        val month = components.month
        val day = components.day
        if (month !in 1..12 || day !in 1..30) return ""

        if (L10n.language == Language.EN) return "L$month/$day"
        if (day == 1) {
            val prefix = if (components.isLeapMonth) "闰" else ""
            return prefix + lunarMonthNames[month - 1] + "月"
        }
        return lunarDayNames[day - 1]
    }

    /** 公历节日优先，其次农历传统节日（闰月不算）。返回原始中文名。 */
    fun festival(millis: Long): String? {
        val date = localDate(millis)
        val solarKey = String.format(Locale.ROOT, "%02d-%02d", date.monthValue, date.dayOfMonth)
        solarFestivalNames[solarKey]?.let { return it }

        val components = lunarLookup.componentsAt(millis) ?: return null
        if (components.isLeapMonth) return null
        val month = components.month
        val day = components.day
        return when (month to day) {
            1 to 1 -> "春节"
            1 to 15 -> "元宵节"
            5 to 5 -> "端午节"
            7 to 7 -> "七夕"
            8 to 15 -> "中秋节"
            9 to 9 -> "重阳节"
            12 to 8 -> "腊八节"
            12 to 23, 12 to 24 -> "小年"
            12 to 29, 12 to 30 -> "除夕"
            else -> null
        }
    }

    /** 当天命中的节气名（2000–2099 系数表 + 2025/2026 pinned 表，与 Mac 逐值一致）。 */
    fun solarTerm(millis: Long): String? {
        val date = localDate(millis)
        for (index in solarTermNames.indices) {
            if (solarTermMonth(index) != date.monthValue) continue
            val termDay = solarTermDay(year = date.year, index = index) ?: continue
            if (termDay == date.dayOfMonth) return solarTermNames[index]
        }
        return null
    }

    fun holidayInfo(millis: Long): CalendarHoliday? =
        officialSchedule[dateKey(millis)]

    /** 中文名 → 当前语言名；英文查表缺失时原样返回。 */
    fun localizedName(value: String): String {
        if (L10n.language != Language.EN) return value
        return englishNames[value] ?: value
    }

    private fun dateKey(millis: Long): String = localDate(millis).toString()

    private fun solarTermMonth(index: Int): Int = index / 2 + 1

    /** 节气日：2025/2026 走 pinned 表，2000–2099 走通式（含闰年修正，与 Mac 实现一致）。 */
    internal fun solarTermDay(year: Int, index: Int): Int? {
        pinnedSolarTermDays[year]?.getOrNull(index)?.let { return it }
        if (year !in 2000..2099 || index !in solarTermCoefficients.indices) return null
        val yearInCentury = year % 100
        val leapCorrection = (yearInCentury - 1) / 4
        return floor(yearInCentury * 0.2422 + solarTermCoefficients[index]).toInt() - leapCorrection
    }

    /** epoch 秒（Double，同步协议单位）→ 毫秒（Long，本模块计算单位）。 */
    fun secondsToMillis(seconds: Double): Long = (seconds * MILLIS_PER_SECOND).toLong()

    /** 毫秒 → epoch 秒。 */
    fun millisToSeconds(millis: Long): Double = millis / MILLIS_PER_SECOND.toDouble()

    const val MILLIS_PER_SECOND = 1_000.0
    const val MILLIS_PER_DAY = 24L * 60L * 60L * 1_000L
}
