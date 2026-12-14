package app.luma.android.feature.calendar

import app.luma.android.core.json.JsonCodec
import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 重复事件测试（同步协议 §5 `calendar.events.recurrence`）：
 * - payload/events.json 编解码：可选字段、缺省省略、未知取值前向兼容；
 * - 展开规则：daily/weekly/monthly/yearly 的命中日、首次发生下界、本地时/分保持、
 *   月视图按天聚合与按发生时刻排序；
 * - 商店：增改/同步应用保留 recurrence，`occurrencesOn`/`eventsOn`/计数含展开。
 */
class CalendarRecurrenceTest {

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

    private val zone: ZoneId get() = ZoneId.systemDefault()

    private fun millisAt(year: Int, month: Int, day: Int, hour: Int = 9, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    private fun dayStart(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun event(
        title: String = "事件",
        dateMillis: Long,
        recurrence: CalendarRecurrence? = null,
        reminderLead: CalendarReminderLead? = null,
        id: UUID = UUID.randomUUID(),
    ): LumaCalendarEvent = LumaCalendarEvent(
        id = id,
        title = title,
        date = CalendarData.millisToSeconds(dateMillis),
        reminderLead = reminderLead,
        createdAt = 1.0,
        recurrence = recurrence,
    )

    // ---- payload / events.json 编解码 ----

    @Test
    fun buildPayloadWritesRecurrenceAndOmitsWhenAbsent() {
        val recurring = event("每周例会", dateMillis = 1_800_000_000_000, recurrence = CalendarRecurrence.WEEKLY)
        val payload = EventCodec.buildPayload(recurring)
        assertEquals("weekly", payload.getValue("recurrence").jsonPrimitive.content)
        assertEquals(
            setOf("title", "date", "recurrence", "createdAt"),
            payload.keys,
        )

        val oneOff = event("一次性", dateMillis = 1_800_000_000_000, recurrence = null)
        assertFalse("缺省=不重复，不写字段（Mac encodeIfPresent 语义）", "recurrence" in EventCodec.buildPayload(oneOff))
    }

    @Test
    fun eventFromPayloadRoundTripsAllRecurrenceValues() {
        for (recurrence in CalendarRecurrence.entries) {
            val original = event("循环", dateMillis = 1_800_000_000_000, recurrence = recurrence)
            val payload = EventCodec.buildPayload(original)
            val decoded = requireNotNull(EventCodec.eventFromPayload(original.id, payload))
            assertEquals(recurrence, decoded.recurrence)
            assertEquals(original, decoded)
        }
    }

    @Test
    fun eventFromPayloadIsLenientToUnknownOrMalformedRecurrence() {
        val id = UUID.randomUUID()
        fun payloadWithRecurrence(value: String?): JsonObject = buildJsonObject {
            put("title", "事件")
            put("date", 1_800_000_000.0)
            put("createdAt", 1_800_000_000.0)
            if (value != null) put("recurrence", value)
        }

        // 未来版本新增的重复规则：按不重复读取，但事件本身保留，其余字段不丢。
        val unknown = requireNotNull(EventCodec.eventFromPayload(id, payloadWithRecurrence("weekdays")))
        assertNull(unknown.recurrence)
        assertEquals("事件", unknown.title)

        // 缺省字段：旧 payload（Mac 旧版/Android 旧版）同样按不重复。
        assertNull(requireNotNull(EventCodec.eventFromPayload(id, payloadWithRecurrence(null))).recurrence)

        // 类型不对也不丢弃整条事件。
        val malformed = JsonObject(
            mapOf(
                "title" to kotlinx.serialization.json.JsonPrimitive("事件"),
                "date" to kotlinx.serialization.json.JsonPrimitive(1.0),
                "reminderLead" to kotlinx.serialization.json.JsonPrimitive(15),
                "createdAt" to kotlinx.serialization.json.JsonPrimitive(2.0),
                "recurrence" to JsonObject(emptyMap()),
            ),
        )
        val decodedMalformed = requireNotNull(EventCodec.eventFromPayload(id, malformed))
        assertNull(decodedMalformed.recurrence)
        assertEquals(CalendarReminderLead.FIFTEEN_MINUTES, decodedMalformed.reminderLead)
    }

    @Test
    fun eventFileCodecRoundTripsRecurrenceAndKeepsOldFilesReadable() {
        val recurring = LumaCalendarEvent(
            id = UUID.fromString("e1111111-1111-1111-1111-111111111111"),
            title = "每月账单",
            date = 1_800_000_000.0,
            reminderLead = CalendarReminderLead.ONE_HOUR,
            createdAt = 1_700_000_000.0,
            recurrence = CalendarRecurrence.MONTHLY,
        )
        val bytes = EventFileCodec.encode(listOf(recurring))
        assertEquals(listOf(recurring), requireNotNull(EventFileCodec.decode(bytes)))

        val array = JsonCodec.json.decodeFromString(
            kotlinx.serialization.json.JsonArray.serializer(),
            bytes.decodeToString(),
        )
        val obj = array.single() as JsonObject
        assertEquals("monthly", obj.getValue("recurrence").jsonPrimitive.content)
        assertEquals(
            setOf("id", "title", "date", "reminderLead", "recurrence", "createdAt"),
            obj.keys,
        )

        // 旧版 events.json（无 recurrence）照常解析为一次性事件。
        val legacy = """[{"id":"e1111111-1111-1111-1111-111111111111","title":"旧事件","date":1800000000.0,"createdAt":1700000000.0}]"""
        val decodedLegacy = requireNotNull(EventFileCodec.decode(legacy.toByteArray()))
        assertNull(decodedLegacy.single().recurrence)
    }

    // ---- 展开规则 ----

    @Test
    fun nonRecurringEventOccursOnlyOnItsOwnDay() {
        val base = millisAt(2026, 3, 1, 9, 30)
        val oneOff = event("一次性", dateMillis = base)
        assertEquals(listOf(base), CalendarRecurrenceExpander.occurrencesOn(oneOff, dayStart(2026, 3, 1)))
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(oneOff, dayStart(2026, 3, 2)).isEmpty())
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(oneOff, dayStart(2026, 2, 28)).isEmpty())
    }

    @Test
    fun dailyRecurrenceExpandsEveryDayFromFirstOccurrenceForward() {
        val daily = event("吃药", dateMillis = millisAt(2026, 3, 1, 9, 30), recurrence = CalendarRecurrence.DAILY)

        assertTrue("首次发生之前不展开", CalendarRecurrenceExpander.occurrencesOn(daily, dayStart(2026, 2, 28)).isEmpty())
        assertEquals(listOf(millisAt(2026, 3, 1, 9, 30)), CalendarRecurrenceExpander.occurrencesOn(daily, dayStart(2026, 3, 1)))
        assertEquals(listOf(millisAt(2026, 3, 2, 9, 30)), CalendarRecurrenceExpander.occurrencesOn(daily, dayStart(2026, 3, 2)))
        assertEquals(listOf(millisAt(2026, 3, 31, 9, 30)), CalendarRecurrenceExpander.occurrencesOn(daily, dayStart(2026, 3, 31)))

        val byDay = CalendarRecurrenceExpander.occurrencesByDay(daily.let(::listOf), dayStart(2026, 3, 1), dayStart(2026, 3, 7))
        assertEquals(
            (1..7).map { dayStart(2026, 3, it) },
            byDay.keys.toList(),
        )
        assertEquals(
            (1..7).map { millisAt(2026, 3, it, 9, 30) },
            byDay.values.flatMap { list -> list.map { it.dateMillis } },
        )
    }

    @Test
    fun weeklyRecurrenceMatchesSameWeekdayEverySevenDays() {
        // 2026-03-02 是周一。
        val weekly = event("周会", dateMillis = millisAt(2026, 3, 2, 10, 0), recurrence = CalendarRecurrence.WEEKLY)

        assertEquals(1, CalendarRecurrenceExpander.occurrencesOn(weekly, dayStart(2026, 3, 2)).size)
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(weekly, dayStart(2026, 3, 3)).isEmpty())
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(weekly, dayStart(2026, 3, 8)).isEmpty())
        assertEquals(listOf(millisAt(2026, 3, 9, 10, 0)), CalendarRecurrenceExpander.occurrencesOn(weekly, dayStart(2026, 3, 9)))
        assertEquals(listOf(millisAt(2026, 3, 16, 10, 0)), CalendarRecurrenceExpander.occurrencesOn(weekly, dayStart(2026, 3, 16)))

        val byDay = CalendarRecurrenceExpander.occurrencesByDay(listOf(weekly), dayStart(2026, 3, 2), dayStart(2026, 3, 22))
        assertEquals(
            listOf(dayStart(2026, 3, 2), dayStart(2026, 3, 9), dayStart(2026, 3, 16)),
            byDay.keys.toList(),
        )
    }

    @Test
    fun monthlyRecurrenceSkipsMonthsWithoutThatDay() {
        // 1 月 31 日：2 月没有 31 日 → 跳过；4 月没有 31 日 → 跳过。
        val monthly = event("月底结算", dateMillis = millisAt(2026, 1, 31, 8, 15), recurrence = CalendarRecurrence.MONTHLY)

        assertEquals(listOf(millisAt(2026, 1, 31, 8, 15)), CalendarRecurrenceExpander.occurrencesOn(monthly, dayStart(2026, 1, 31)))
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(monthly, dayStart(2026, 2, 28)).isEmpty())
        assertEquals(listOf(millisAt(2026, 3, 31, 8, 15)), CalendarRecurrenceExpander.occurrencesOn(monthly, dayStart(2026, 3, 31)))
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(monthly, dayStart(2026, 4, 30)).isEmpty())
        assertEquals(listOf(millisAt(2026, 5, 31, 8, 15)), CalendarRecurrenceExpander.occurrencesOn(monthly, dayStart(2026, 5, 31)))

        // 区间聚合：2026-01-01..2026-06-30 只命中 1/31、3/31、5/31。
        val byDay = CalendarRecurrenceExpander.occurrencesByDay(listOf(monthly), dayStart(2026, 1, 1), dayStart(2026, 6, 30))
        assertEquals(
            listOf(dayStart(2026, 1, 31), dayStart(2026, 3, 31), dayStart(2026, 5, 31)),
            byDay.keys.toList(),
        )
    }

    @Test
    fun yearlyRecurrenceLeapDayOnlyAppearsInLeapYears() {
        // 2024-02-29（闰年）起每年重复。
        val yearly = event("闰日纪念", dateMillis = millisAt(2024, 2, 29, 12, 0), recurrence = CalendarRecurrence.YEARLY)

        assertEquals(listOf(millisAt(2024, 2, 29, 12, 0)), CalendarRecurrenceExpander.occurrencesOn(yearly, dayStart(2024, 2, 29)))
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(yearly, dayStart(2025, 2, 28)).isEmpty())
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(yearly, dayStart(2025, 3, 1)).isEmpty())
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(yearly, dayStart(2026, 2, 28)).isEmpty())
        assertEquals(listOf(millisAt(2028, 2, 29, 12, 0)), CalendarRecurrenceExpander.occurrencesOn(yearly, dayStart(2028, 2, 29)))

        val byDay = CalendarRecurrenceExpander.occurrencesByDay(listOf(yearly), dayStart(2024, 1, 1), dayStart(2029, 12, 31))
        assertEquals(
            listOf(dayStart(2024, 2, 29), dayStart(2028, 2, 29)),
            byDay.keys.toList(),
        )

        // 非闰日起的每年重复：普通 2 月 28 日每年命中。
        val normal = event("周年", dateMillis = millisAt(2025, 6, 18, 7, 0), recurrence = CalendarRecurrence.YEARLY)
        assertEquals(listOf(millisAt(2028, 6, 18, 7, 0)), CalendarRecurrenceExpander.occurrencesOn(normal, dayStart(2028, 6, 18)))
        assertTrue(CalendarRecurrenceExpander.occurrencesOn(normal, dayStart(2028, 6, 19)).isEmpty())
    }

    @Test
    fun occurrenceKeepsLocalHourMinuteAndMarksGeneratedInstances() {
        val base = millisAt(2026, 3, 1, 23, 45)
        val daily = event("夜跑", dateMillis = base, recurrence = CalendarRecurrence.DAILY)

        val nextDay = CalendarRecurrenceExpander.occurrencesOn(daily, dayStart(2026, 3, 2)).single()
        assertEquals(23 to 45, CalendarData.hourMinute(nextDay))

        val occurrences = CalendarRecurrenceExpander.occurrencesOn(listOf(daily), dayStart(2026, 3, 2))
        val occurrence = occurrences.single()
        assertEquals(nextDay, occurrence.dateMillis)
        assertTrue(occurrence.isRecurringInstance)

        val baseOccurrence = CalendarRecurrenceExpander.occurrencesOn(listOf(daily), dayStart(2026, 3, 1)).single()
        assertFalse("首次发生日不算生成的重复实例", baseOccurrence.isRecurringInstance)
    }

    @Test
    fun dayOccurrencesAreSortedByOccurrenceTimeAcrossEvents() {
        // 周一 09:00 开始的每日事件；周三 08:00 的一次性事件。
        // 周三当天必须先显示 08:00 的一次性事件，再显示 09:00 的重复发生。
        val daily = event("每日站会", dateMillis = millisAt(2026, 3, 2, 9, 0), recurrence = CalendarRecurrence.DAILY)
        val oneOff = event("周三体检", dateMillis = millisAt(2026, 3, 4, 8, 0))
        val occurrences = CalendarRecurrenceExpander.occurrencesOn(
            listOf(daily, oneOff),
            dayStart(2026, 3, 4),
        )
        assertEquals(listOf("周三体检", "每日站会"), occurrences.map { it.event.title })
        assertEquals(listOf(millisAt(2026, 3, 4, 8, 0), millisAt(2026, 3, 4, 9, 0)), occurrences.map { it.dateMillis })
    }

    @Test
    fun occurrenceAggregationOnlyIncludesDaysInsideRange() {
        val daily = event("每日", dateMillis = millisAt(2026, 3, 1, 9, 0), recurrence = CalendarRecurrence.DAILY)
        val byDay = CalendarRecurrenceExpander.occurrencesByDay(listOf(daily), dayStart(2026, 3, 5), dayStart(2026, 3, 7))
        assertEquals(
            listOf(dayStart(2026, 3, 5), dayStart(2026, 3, 6), dayStart(2026, 3, 7)),
            byDay.keys.toList(),
        )
        // 反向区间/空区间返回空表。
        assertTrue(CalendarRecurrenceExpander.occurrencesByDay(listOf(daily), dayStart(2026, 3, 7), dayStart(2026, 3, 5)).isEmpty())
    }

    // ---- 商店 + 同步保留 ----

    private class InMemoryEventStorage : CalendarEventStorage {
        var events: List<LumaCalendarEvent> = emptyList()
        override fun readEvents(): List<LumaCalendarEvent> = events
        override fun writeEvents(events: List<LumaCalendarEvent>) {
            this.events = events
        }
    }

    private class RecordingScheduler : CalendarReminderScheduling {
        val scheduled = mutableListOf<CalendarScheduledReminder>()
        override fun schedule(reminder: CalendarScheduledReminder) {
            scheduled.add(reminder)
        }

        override fun cancel(eventIds: List<UUID>) = Unit
    }

    private val nowSeconds = 1_800_000_000.0
    private lateinit var storage: InMemoryEventStorage
    private lateinit var scheduler: RecordingScheduler
    private lateinit var store: CalendarEventStore

    @Before
    fun setUp() {
        storage = InMemoryEventStorage()
        scheduler = RecordingScheduler()
        store = CalendarEventStore(storage, scheduler) { nowSeconds }
    }

    @Test
    fun storeAddAndUpdatePreserveRecurrence() {
        val baseMillis = millisAt(2026, 3, 2, 10, 0)
        val created = requireNotNull(
            store.addEvent(
                title = "周会",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = CalendarReminderLead.AT_TIME,
                recurrence = CalendarRecurrence.WEEKLY,
            ),
        )
        assertEquals(CalendarRecurrence.WEEKLY, created.recurrence)
        assertEquals(CalendarRecurrence.WEEKLY, storage.events.single().recurrence)

        assertTrue(
            store.updateEvent(
                id = created.id,
                title = "双周会",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = null,
                recurrence = CalendarRecurrence.MONTHLY,
            ),
        )
        assertEquals(CalendarRecurrence.MONTHLY, requireNotNull(store.event(created.id)).recurrence)

        // 显式传 null：清除重复规则（编辑器选择「不重复」）。
        assertTrue(
            store.updateEvent(
                id = created.id,
                title = "单次会",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = null,
                recurrence = null,
            ),
        )
        assertNull(requireNotNull(store.event(created.id)).recurrence)
    }

    @Test
    fun buildRecordAndApplyRecordsPreserveRecurrence() {
        val baseMillis = millisAt(2026, 4, 1, 8, 0)
        val event = requireNotNull(
            store.addEvent(
                title = "晨跑",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = null,
                recurrence = CalendarRecurrence.DAILY,
            ),
        )
        val record = store.buildRecord(event.id.toString(), RecordMeta("d1", 1.0), isTombstone = false)
        assertEquals("daily", record.payload.getValue("recurrence").jsonPrimitive.content)
        assertEquals(setOf("title", "date", "recurrence", "createdAt"), record.payload.keys)

        // 同步应用：从远端 payload 解出 recurrence 并落盘。
        val remoteId = UUID.randomUUID()
        val remotePayload = buildJsonObject {
            put("title", "远端每年")
            put("date", 1_800_000_000.0)
            put("createdAt", 1_700_000_000.0)
            put("recurrence", "yearly")
        }
        store.applyRecords(
            listOf(
                SyncRecord(remoteId.toString(), "device-2", 1_800_000_000.0, null, remotePayload),
            ),
        )
        val applied = requireNotNull(store.event(remoteId))
        assertEquals(CalendarRecurrence.YEARLY, applied.recurrence)
        assertEquals(CalendarRecurrence.YEARLY, storage.events.single().recurrence)
        assertEquals(
            remotePayload,
            store.buildRecord(remoteId.toString(), RecordMeta("d2", 2.0), isTombstone = false).payload,
        )
    }

    @Test
    fun storeDayQueriesIncludeRecurringOccurrencesAndCounts() {
        val baseMillis = millisAt(2026, 3, 2, 9, 0) // 周一
        requireNotNull(
            store.addEvent(
                title = "每日站会",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = null,
                recurrence = CalendarRecurrence.DAILY,
            ),
        )
        requireNotNull(
            store.addEvent(
                title = "周三体检",
                date = CalendarData.millisToSeconds(millisAt(2026, 3, 4, 8, 0)),
                reminderLead = null,
            ),
        )

        // 周三：两个事件（重复展开 + 一次性），按发生时刻升序。
        val wednesday = store.occurrencesOn(dayStart(2026, 3, 4))
        assertEquals(listOf("周三体检", "每日站会"), wednesday.map { it.event.title })
        assertEquals(listOf("周三体检", "每日站会"), store.eventsOn(dayStart(2026, 3, 4)).map { it.title })

        // 周日：只有重复的每日站会（一次性事件不出现）。
        val sunday = store.occurrencesOn(dayStart(2026, 3, 8))
        assertEquals(listOf("每日站会"), sunday.map { it.event.title })
        assertEquals(millisAt(2026, 3, 8, 9, 0), sunday.single().dateMillis)

        // 月视图计数：3/2..3/8 每天 1 个，周三 2 个。
        val counts = store.occurrenceCountsByDay(dayStart(2026, 3, 2), dayStart(2026, 3, 8))
        assertEquals((2..8).map { dayStart(2026, 3, it) }, counts.keys.toList())
        assertEquals(2, counts.getValue(dayStart(2026, 3, 4)))
        assertEquals(1, counts.getValue(dayStart(2026, 3, 8)))
    }

    @Test
    fun recurringEventReminderStillSchedulesOnceForTheEvent() {
        // 重复事件提醒只按首次发生排一条（每事件一个 PendingIntent；后续发生不重复提醒）。
        // now = 1_800_000_000（2027-01-15），首次发生取 2027-03-01 10:00（未来）。
        val baseMillis = millisAt(2027, 3, 1, 10, 0)
        requireNotNull(
            store.addEvent(
                title = "周会",
                date = CalendarData.millisToSeconds(baseMillis),
                reminderLead = CalendarReminderLead.FIVE_MINUTES,
                recurrence = CalendarRecurrence.WEEKLY,
            ),
        )
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(CalendarData.millisToSeconds(baseMillis) - 300.0, scheduler.scheduled.single().fireSeconds, 0.0)
    }
}
