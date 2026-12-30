package app.luma.android.feature.calendar

import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/**
 * CalendarData 纯逻辑测试（节气表 / 农历判定 / 节假日表 / 网格 / 文案格式）。
 *
 * - 固定 Locale=中文、TimeZone=Asia/Shanghai，保证文案与时区断言稳定；
 * - 节气已知日对照 Mac pinnedSolarTermDays 逐值一致；
 * - 农历用已知日期表假 LunarLookup（android.icu 只在真机可用），
 *   验证农历文案 / 春节判定 / 闰月豁免等管线逻辑。
 */
class CalendarDataTest {

    companion object {
        private val savedLocale: Locale = Locale.getDefault()
        private val savedZone: TimeZone = TimeZone.getDefault()

        @BeforeClass
        @JvmStatic
        fun pinLocaleAndZone() {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        }

        @AfterClass
        @JvmStatic
        fun restoreLocaleAndZone() {
            Locale.setDefault(savedLocale)
            TimeZone.setDefault(savedZone)
        }
    }

    /** 已知农历日期（真实历书）：2025/2026 正月初一、2025 元宵、2025 端午等。 */
    private val fakeLunar = LunarLookup { epochMillis ->
        val date = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault())
        when (date.toString()) {
            "2025-01-29" -> LunarComponents(1, 1, isLeapMonth = false) // 乙巳年正月初一
            "2025-02-12" -> LunarComponents(1, 15, isLeapMonth = false) // 正月十五
            "2026-02-17" -> LunarComponents(1, 1, isLeapMonth = false) // 丙午年正月初一
            "2025-05-31" -> LunarComponents(5, 5, isLeapMonth = false)  // 五月初五
            "2025-07-15" -> LunarComponents(5, 5, isLeapMonth = true)  // 伪造闰五月
            "2025-07-10" -> LunarComponents(6, 1, isLeapMonth = true)  // 伪造闰六月初一
            else -> null
        }
    }

    @Before
    fun installFakeLunar() {
        CalendarData.installLunarLookupForTesting(fakeLunar)
    }

    @After
    fun restoreLunarLookup() {
        CalendarData.installLunarLookupForTesting(null)
    }

    private fun millis(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    // ---- 节气：pinned 表已知日（对照 Mac pinnedSolarTermDays） ----

    @Test
    fun solarTermKnownDatesMatchMacPinnedTable() {
        assertEquals("立春", CalendarData.solarTerm(millis(2026, 2, 4)))
        assertEquals("清明", CalendarData.solarTerm(millis(2026, 4, 5)))
        assertEquals("小寒", CalendarData.solarTerm(millis(2026, 1, 5)))
        assertEquals("冬至", CalendarData.solarTerm(millis(2026, 12, 22)))

        assertEquals("立春", CalendarData.solarTerm(millis(2025, 2, 3)))
        assertEquals("清明", CalendarData.solarTerm(millis(2025, 4, 4)))
        assertEquals("冬至", CalendarData.solarTerm(millis(2025, 12, 21)))

        assertNull("非节气日应为 null", CalendarData.solarTerm(millis(2026, 2, 5)))
        assertNull(CalendarData.solarTerm(millis(2025, 6, 15)))
    }

    @Test
    fun solarTermFormulaYearMatchesMacComputation() {
        // floor(24×0.2422+3.87)=9，闰修正 (24-1)/4=5 → 9-5=4（与 Mac 实现逐算一致）。
        assertEquals(4, CalendarData.solarTermDay(year = 2024, index = 2))
        assertEquals("立春", CalendarData.solarTerm(millis(2024, 2, 4)))

        // 2033 小寒：floor(33×0.2422+5.4055)=13，(33-1)/4=8 → 5。
        assertEquals(5, CalendarData.solarTermDay(year = 2033, index = 0))

        // 越界年份返回 null。
        assertNull(CalendarData.solarTermDay(year = 1999, index = 0))
        assertNull(CalendarData.solarTermDay(year = 2100, index = 0))
        assertNull(CalendarData.solarTermDay(year = 2024, index = 24))
    }

    @Test
    fun everyPinnedYearHasExactlyTwentyFourSolarTermsInOrder() {
        for (year in listOf(2025, 2026)) {
            val hit = mutableListOf<String>()
            var date = LocalDate.of(year, 1, 1)
            val last = LocalDate.of(year, 12, 31)
            while (!date.isAfter(last)) {
                val millisOfDay = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                CalendarData.solarTerm(millisOfDay)?.let { hit.add(it) }
                date = date.plusDays(1)
            }
            assertEquals("pinned 表必须全年恰好 24 个节气：$year", CalendarData.solarTermNames, hit)
        }
    }

    // ---- 农历正月初一判定 ----

    @Test
    fun lunarNewYearDayShowsSpringFestivalAndMonthName() {
        assertEquals("春节", CalendarData.festival(millis(2025, 1, 29)))
        assertEquals("正月", CalendarData.lunarText(millis(2025, 1, 29)))

        assertEquals("春节", CalendarData.festival(millis(2026, 2, 17)))
        assertEquals("正月", CalendarData.lunarText(millis(2026, 2, 17)))
    }

    @Test
    fun lunarFifteenthShowsLanternFestival() {
        assertEquals("元宵节", CalendarData.festival(millis(2025, 2, 12)))
        assertEquals("十五", CalendarData.lunarText(millis(2025, 2, 12)))
    }

    @Test
    fun lunarFifthOfFifthMonthShowsDragonBoatFestival() {
        assertEquals("端午节", CalendarData.festival(millis(2025, 5, 31)))
        assertEquals("初五", CalendarData.lunarText(millis(2025, 5, 31)))
    }

    @Test
    fun leapLunarMonthIsExcludedFromFestivals() {
        // 闰五月初五不算端午（Mac：guard isLeapMonth != true）。
        assertNull(CalendarData.festival(millis(2025, 7, 15)))
        // 闰月初一文案带「闰」前缀。
        assertEquals("闰六月", CalendarData.lunarText(millis(2025, 7, 10)))
    }

    // ---- 生产农历表（LunarTableLookup，与 Mac Calendar(.chinese) 逐日一致） ----

    @Test
    fun productionLunarTableMatchesMacFor2027BoundaryYear() {
        // ICU 曾把 2027 春节算在 2/7（比 Mac / 官方历法晚一天）；年表必须与 Mac 一致：2/6 正月初一。
        val lookup = LunarTableLookup
        assertEquals(LunarComponents(12, 28, false), lookup.componentsAt(millis(2027, 2, 4)))
        assertEquals(LunarComponents(12, 29, false), lookup.componentsAt(millis(2027, 2, 5)))
        assertEquals(LunarComponents(1, 1, false), lookup.componentsAt(millis(2027, 2, 6)))
        assertEquals(LunarComponents(1, 11, false), lookup.componentsAt(millis(2027, 2, 16)))
        assertEquals(LunarComponents(1, 12, false), lookup.componentsAt(millis(2027, 2, 17)))
        assertEquals(LunarComponents(1, 15, false), lookup.componentsAt(millis(2027, 2, 20)))
        assertEquals(LunarComponents(1, 30, false), lookup.componentsAt(millis(2027, 3, 7)))
        assertEquals(LunarComponents(2, 1, false), lookup.componentsAt(millis(2027, 3, 8)))
    }

    @Test
    fun productionLunarTableMatchesMacForOtherKnownBoundaries() {
        val lookup = LunarTableLookup
        // 2030 春节：Apple / 官方 2/3 正月初一（ICU 算作 2/2）。
        assertEquals(LunarComponents(12, 30, false), lookup.componentsAt(millis(2030, 2, 2)))
        assertEquals(LunarComponents(1, 1, false), lookup.componentsAt(millis(2030, 2, 3)))
        // 2025 闰六月与 2025/2026 春节。
        assertEquals(LunarComponents(6, 1, true), lookup.componentsAt(millis(2025, 7, 25)))
        assertEquals(LunarComponents(1, 1, false), lookup.componentsAt(millis(2025, 1, 29)))
        assertEquals(LunarComponents(1, 1, false), lookup.componentsAt(millis(2026, 2, 17)))
        // 2018 十月初一：Apple / 官方 11/8（ICU 算作 11/7）。
        assertEquals(LunarComponents(9, 29, false), lookup.componentsAt(millis(2018, 11, 6)))
        assertEquals(LunarComponents(10, 1, false), lookup.componentsAt(millis(2018, 11, 8)))
        // 超出年表范围返回 null。
        assertNull(lookup.componentsAt(millis(1899, 12, 31)))
        assertNull(lookup.componentsAt(millis(2101, 2, 1)))
    }

    @Test
    fun productionLunarTableDrivesFestivalAndLunarText() {
        CalendarData.installLunarLookupForTesting(null)
        assertEquals("春节", CalendarData.festival(millis(2027, 2, 6)))
        assertEquals("正月", CalendarData.lunarText(millis(2027, 2, 6)))
        assertEquals("除夕", CalendarData.festival(millis(2027, 2, 5)))
        assertEquals("十二", CalendarData.lunarText(millis(2027, 2, 17)))
        assertEquals("元宵节", CalendarData.festival(millis(2027, 2, 20)))
    }

    // ---- 公历节日 ----

    @Test
    fun solarFestivalsMatchByMonthDay() {
        assertEquals("劳动节", CalendarData.festival(millis(2025, 5, 1)))
        assertEquals("国庆节", CalendarData.festival(millis(2025, 10, 1)))
        assertEquals("元旦", CalendarData.festival(millis(2025, 1, 1)))
        assertEquals("圣诞节", CalendarData.festival(millis(2025, 12, 25)))
        assertNull(CalendarData.festival(millis(2025, 3, 15)))
    }

    // ---- 法定节假日 + 调休表 ----

    @Test
    fun officialScheduleCovers2025And2026StatutoryDays() {
        assertEquals(72, CalendarData.officialSchedule.size)

        assertEquals(
            CalendarHoliday("国庆节、中秋节", CalendarHolidayKind.HOLIDAY),
            CalendarData.holidayInfo(millis(2025, 10, 1)),
        )
        assertEquals(
            CalendarHoliday("春节", CalendarHolidayKind.HOLIDAY),
            CalendarData.holidayInfo(millis(2025, 1, 28)),
        )
        assertEquals(
            CalendarHoliday("春节", CalendarHolidayKind.HOLIDAY),
            CalendarData.holidayInfo(millis(2026, 2, 17)),
        )
        assertEquals(
            CalendarHoliday("端午节", CalendarHolidayKind.HOLIDAY),
            CalendarData.holidayInfo(millis(2025, 6, 1)),
        )
        assertEquals(
            CalendarHoliday("元旦", CalendarHolidayKind.HOLIDAY),
            CalendarData.holidayInfo(millis(2026, 1, 3)),
        )

        assertEquals(
            CalendarHoliday("春节调休", CalendarHolidayKind.WORKDAY),
            CalendarData.holidayInfo(millis(2025, 1, 26)),
        )
        assertEquals(
            CalendarHoliday("国庆节调休", CalendarHolidayKind.WORKDAY),
            CalendarData.holidayInfo(millis(2025, 10, 11)),
        )
        assertEquals(
            CalendarHoliday("元旦调休", CalendarHolidayKind.WORKDAY),
            CalendarData.holidayInfo(millis(2026, 1, 4)),
        )
        assertEquals(
            CalendarHoliday("国庆节调休", CalendarHolidayKind.WORKDAY),
            CalendarData.holidayInfo(millis(2026, 10, 10)),
        )

        assertNull("普通工作日无节假日标记", CalendarData.holidayInfo(millis(2025, 3, 15)))
        assertNull(CalendarData.holidayInfo(millis(2027, 10, 1)))
    }

    @Test
    fun holidayAndSolarFestivalCanCoexist() {
        // 2025-10-01：公历节日「国庆节」+ 法定假「国庆节、中秋节」同时命中。
        assertEquals("国庆节", CalendarData.festival(millis(2025, 10, 1)))
        assertNotNull(CalendarData.holidayInfo(millis(2025, 10, 1)))
    }

    @Test
    fun workdayKindLabelShowsBanBadge() {
        val days = CalendarData.monthDays(containing = millis(2025, 10, 1), today = millis(2025, 10, 1))
        // 2025-10-11 国庆调休：label 为「班」。
        val makeupDay = days.first { it.dayNumber == 11 && it.isInDisplayedMonth }
        assertEquals(
            "2025-10-11",
            java.time.LocalDate.ofInstant(java.time.Instant.ofEpochMilli(makeupDay.date), ZoneId.systemDefault()).toString(),
        )
        assertEquals("班", makeupDay.label)
    }

    // ---- 月网格 ----

    @Test
    fun monthGridStartsOnMondayAndCoversWholeWeeks() {
        // 2025-06-01 为周日 → 前导 6 天；30 天 → 36 格 → 补 6 → 共 42 格。
        val days = CalendarData.monthDays(containing = millis(2025, 6, 15), today = millis(2025, 6, 15))
        assertEquals(42, days.size)
        assertEquals(0, days.size % 7)

        assertEquals(millis(2025, 5, 26), days.first().date)
        assertFalse(days.first().isInDisplayedMonth)
        assertEquals(millis(2025, 7, 6), days.last().date)
        assertFalse(days.last().isInDisplayedMonth)

        val firstOfJune = days[6]
        assertEquals(1, firstOfJune.dayNumber)
        assertTrue(firstOfJune.isInDisplayedMonth)
        assertTrue(firstOfJune.isWeekend) // 2025-06-01 周日

        // 每行行首都是周一。
        (0 until 6).forEach { row ->
            val rowStart = LocalDate.of(2025, 5, 26).plusDays((row * 7).toLong())
            assertEquals(rowStart.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                days[row * 7].date)
        }
    }

    @Test
    fun monthGridMarksTodayAndWeekends() {
        val days = CalendarData.monthDays(containing = millis(2025, 6, 15), today = millis(2025, 6, 15))
        val today = days.first { it.dayNumber == 15 }
        assertTrue(today.isToday)
        assertEquals(millis(2025, 6, 15), today.date)

        assertTrue(days.first { it.dayNumber == 14 }.isWeekend) // 周六
        assertFalse(days.first { it.dayNumber == 16 }.isWeekend) // 周一

        // today 只标一天。
        assertEquals(1, days.count { it.isToday })
    }

    @Test
    fun weekGridStartsOnMonday() {
        // 2025-06-15 周日所在周：06-09（周一）起 7 天。
        val days = CalendarData.weekDays(containing = millis(2025, 6, 15))
        assertEquals(7, days.size)
        assertEquals(millis(2025, 6, 9), days.first().date)
        assertEquals(millis(2025, 6, 15), days.last().date)
        assertTrue(days.all { it.isInDisplayedMonth })
    }

    // ---- 标题与文案格式 ----

    @Test
    fun monthTitleMatchesChineseFormat() {
        assertEquals("2025年6月", CalendarData.monthTitle(millis(2025, 6, 15)))
        assertEquals("2026年1月", CalendarData.monthTitle(millis(2026, 1, 2)))
    }

    @Test
    fun weekTitleCompletesMonthAndYearBoundaries() {
        // 同月同年的普通周。
        assertEquals("2025年6月9日 – 15日", CalendarData.weekTitle(millis(2025, 6, 12)))
        // 跨月周（2025-06-30 周一所在周跨入 7 月）。
        assertEquals("2025年6月30日 – 7月6日", CalendarData.weekTitle(millis(2025, 7, 3)))
        // 跨年周（2024-12-30 周一所在周跨入 2025）。
        assertEquals("2024年12月30日 – 2025年1月5日", CalendarData.weekTitle(millis(2025, 1, 2)))
    }

    // ---- 日期工具 ----

    @Test
    fun addingMonthsAnchorsAtMonthStart() {
        val juneMid = millis(2025, 6, 15)
        assertEquals(CalendarData.startOfMonth(millis(2025, 7, 1)), CalendarData.addingMonths(1, juneMid))
        assertEquals(CalendarData.startOfMonth(millis(2025, 5, 1)), CalendarData.addingMonths(-1, juneMid))
        assertTrue(CalendarData.isSameMonth(CalendarData.addingMonths(2, juneMid), millis(2025, 8, 20)))
        assertFalse(CalendarData.isSameMonth(juneMid, millis(2025, 7, 1)))
    }

    @Test
    fun startOfWeekAlwaysReturnsMonday() {
        // 2025-06-15 周日 → 当周周一 06-09。
        assertEquals(millis(2025, 6, 9), CalendarData.startOfWeek(millis(2025, 6, 15)))
        // 周一当天 → 自己。
        assertEquals(millis(2025, 6, 9), CalendarData.startOfWeek(millis(2025, 6, 9)))
        assertEquals(millis(2025, 6, 9), CalendarData.startOfWeek(millis(2025, 6, 13)))
    }

    @Test
    fun defaultEventTimeFollowsMacRules() {
        val now = CalendarData.date(onDay = millis(2025, 6, 15), hour = 10, minute = 30)
        // 非当天 → 上午 9 点。
        assertEquals(
            CalendarData.date(onDay = millis(2025, 6, 20), hour = 9, minute = 0),
            CalendarData.defaultEventTime(forDay = millis(2025, 6, 20), now = now),
        )
        // 当天 → 下一个整点。
        assertEquals(
            CalendarData.date(onDay = millis(2025, 6, 15), hour = 11, minute = 0),
            CalendarData.defaultEventTime(forDay = millis(2025, 6, 15), now = now),
        )
        // 23 点后 → 当天最后一分钟。
        val lateNight = CalendarData.date(onDay = millis(2025, 6, 15), hour = 23, minute = 30)
        assertEquals(
            CalendarData.date(onDay = millis(2025, 6, 15), hour = 23, minute = 59),
            CalendarData.defaultEventTime(forDay = millis(2025, 6, 15), now = lateNight),
        )
    }

    @Test
    fun combiningPicksHourAndMinuteFromTime() {
        val day = millis(2025, 6, 20)
        val picked = CalendarData.date(onDay = millis(2025, 1, 1), hour = 14, minute = 45)
        assertEquals(
            CalendarData.date(onDay = day, hour = 14, minute = 45),
            CalendarData.combining(day = day, time = picked),
        )
    }

    @Test
    fun secondsMillisBridgeIsLossless() {
        val seconds = 1_767_229_200.0 // 2026-01-01 00:00:00 +08
        assertEquals(seconds, CalendarData.millisToSeconds(CalendarData.secondsToMillis(seconds)), 0.0)
    }
}
