package app.luma.android.feature.calendar

import app.luma.android.core.json.JsonCodec
import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncEnvelope
import app.luma.android.sync.SyncRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * CalendarEventStore 测试：CRUD + onMutation 写戳契约 + 协议 payload 字段/类型 +
 * fixtures 应用 + 提醒排期规则 + events.json 编解码。
 */
class CalendarEventStoreTest {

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

    private data class Mutation(
        val datasetKey: String,
        val changed: Set<String>,
        val removed: Set<String>,
    )

    private class InMemoryEventStorage : CalendarEventStorage {
        var events: List<LumaCalendarEvent> = emptyList()
        var writes = 0

        override fun readEvents(): List<LumaCalendarEvent> = events

        override fun writeEvents(events: List<LumaCalendarEvent>) {
            this.events = events
            writes++
        }
    }

    private class RecordingScheduler : CalendarReminderScheduling {
        val scheduled = mutableListOf<CalendarScheduledReminder>()
        val canceled = mutableListOf<UUID>()

        override fun schedule(reminder: CalendarScheduledReminder) {
            scheduled.add(reminder)
        }

        override fun cancel(eventIds: List<UUID>) {
            canceled.addAll(eventIds)
        }
    }

    private val nowSeconds = 1_800_000_000.0

    private lateinit var storage: InMemoryEventStorage
    private lateinit var scheduler: RecordingScheduler
    private lateinit var store: CalendarEventStore
    private val mutations = mutableListOf<Mutation>()

    @Before
    fun setUp() {
        storage = InMemoryEventStorage()
        scheduler = RecordingScheduler()
        store = CalendarEventStore(storage, scheduler) { nowSeconds }
        mutations.clear()
        store.onMutation = { datasetKey, changed, removed ->
            mutations.add(Mutation(datasetKey, changed, removed))
        }
    }

    // ---- CRUD + onMutation ----

    @Test
    fun addEventPersistsReportsMutationAndSchedulesReminder() {
        val event = requireNotNull(
            store.addEvent(
                title = "  牙医  ",
                date = nowSeconds + 3_600,
                reminderLead = CalendarReminderLead.FIFTEEN_MINUTES,
            ),
        )

        assertEquals("牙医", event.title)
        assertEquals(nowSeconds + 3_600, event.date, 0.0)
        assertEquals(nowSeconds, event.createdAt, 0.0)
        assertEquals(listOf(event), store.events.value)
        assertEquals(setOf(event.id.toString()), store.liveIds())
        assertTrue(event.id.toString().all { it.isLowerCase() || it.isDigit() || it == '-' })

        assertEquals(
            listOf(Mutation("calendar.events", setOf(event.id.toString()), emptySet())),
            mutations,
        )
        assertEquals(listOf(event), storage.events)
        assertTrue(storage.writes >= 1)

        // 排期：fire = date - 15 分钟。
        assertEquals(1, scheduler.scheduled.size)
        val reminder = scheduler.scheduled.single()
        assertEquals(event.id, reminder.eventID)
        assertEquals(nowSeconds + 2_700, reminder.fireSeconds, 0.0)
        assertEquals("牙医", reminder.title)
    }

    @Test
    fun addEventRejectsBlankTitleWithoutSideEffects() {
        assertNull(
            store.addEvent(title = "   ", date = nowSeconds, reminderLead = CalendarReminderLead.AT_TIME),
        )
        assertTrue(store.events.value.isEmpty())
        assertTrue(mutations.isEmpty())
        assertEquals(0, storage.writes)
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun updateEventChangesFieldsAndFiresMutation() {
        val event = requireNotNull(
            store.addEvent("旧标题", nowSeconds + 3_600, CalendarReminderLead.FIVE_MINUTES),
        )
        scheduler.scheduled.clear()
        scheduler.canceled.clear()
        mutations.clear()

        assertTrue(
            store.updateEvent(
                id = event.id,
                title = " 复诊 ",
                date = nowSeconds + 7_200,
                reminderLead = CalendarReminderLead.ONE_HOUR,
            ),
        )

        val updated = requireNotNull(store.event(event.id))
        assertEquals("复诊", updated.title)
        assertEquals(nowSeconds + 7_200, updated.date, 0.0)
        assertEquals(CalendarReminderLead.ONE_HOUR, updated.reminderLead)
        assertEquals("createdAt 不变", nowSeconds, updated.createdAt, 0.0)

        assertEquals(
            listOf(Mutation("calendar.events", setOf(event.id.toString()), emptySet())),
            mutations,
        )
        // 旧闹钟被取消后按新时间重排。
        assertTrue(event.id in scheduler.canceled)
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(nowSeconds + 7_200 - 3_600, scheduler.scheduled.single().fireSeconds, 0.0)
    }

    @Test
    fun removeEventFiresRemovedMutationAndCancelsAlarm() {
        val event = requireNotNull(
            store.addEvent("要删的", nowSeconds + 3_600, CalendarReminderLead.AT_TIME),
        )
        scheduler.scheduled.clear()
        scheduler.canceled.clear()
        mutations.clear()

        assertTrue(store.removeEvent(event.id))

        assertTrue(store.events.value.isEmpty())
        assertTrue(store.liveIds().isEmpty())
        assertEquals(
            listOf(Mutation("calendar.events", emptySet(), setOf(event.id.toString()))),
            mutations,
        )
        assertTrue(event.id in scheduler.canceled)
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun unknownIdsAreNoOps() {
        assertTrue(
            store.updateEvent(
                id = UUID.randomUUID(),
                title = "x",
                date = nowSeconds,
                reminderLead = null,
            ).not(),
        )
        assertFalse(store.removeEvent(UUID.randomUUID()))
        assertTrue(mutations.isEmpty())
        assertEquals(0, storage.writes)
    }

    // ---- buildRecord：协议 §5 payload 字段与类型 ----

    @Test
    fun buildRecordPayloadMatchesProtocolFieldNamesAndTypes() {
        val event = requireNotNull(
            store.addEvent("牙医", date = 1_500_120_000.0, reminderLead = CalendarReminderLead.FIFTEEN_MINUTES),
        )
        val meta = RecordMeta(deviceId = "device-1", updatedAt = 1_234.5)
        val record = store.buildRecord(event.id.toString(), meta, isTombstone = false)

        assertEquals(event.id.toString(), record.id)
        assertEquals("device-1", record.deviceId)
        assertEquals(1_234.5, record.updatedAt, 0.0)
        assertNull(record.deletedAt)

        val payload = record.payload
        assertEquals(
            "payload 字段必须严格为 title/date/reminderLead/createdAt",
            setOf("title", "date", "reminderLead", "createdAt"),
            payload.keys,
        )
        assertEquals("牙医", payload.getValue("title").jsonPrimitive.content)
        assertEquals(1_500_120_000.0, payload.getValue("date").jsonPrimitive.double, 0.0)
        assertEquals(15, payload.getValue("reminderLead").jsonPrimitive.int)
        assertEquals(nowSeconds, payload.getValue("createdAt").jsonPrimitive.double, 0.0)
    }

    @Test
    fun buildRecordOmitsReminderLeadWhenUnset() {
        val event = requireNotNull(store.addEvent("无提醒", nowSeconds + 100.0, reminderLead = null))
        val payload = store.buildRecord(
            event.id.toString(),
            RecordMeta("d", 1.0),
            isTombstone = false,
        ).payload
        assertEquals(setOf("title", "date", "createdAt"), payload.keys)
        assertFalse("reminderLead=null 时字段必须缺省（Mac encodeIfPresent 语义）", "reminderLead" in payload)
    }

    @Test
    fun buildRecordTombstoneHasEmptyPayload() {
        val record = store.buildRecord(
            "e1111111-1111-1111-1111-111111111111",
            RecordMeta("device-1", updatedAt = 100.0, deletedAt = 200.0),
            isTombstone = true,
        )
        assertEquals(200.0, requireNotNull(record.deletedAt), 0.0)
        assertEquals(JsonObject(emptyMap()), record.payload)
    }

    // ---- applyRecords：全量替换 + 宽松解码 + 回程一致 ----

    @Test
    fun applyRecordsReplacesLiveSetAndRoundTripsPayload() {
        val localOnly = requireNotNull(store.addEvent("本地旧事件", nowSeconds + 60.0, null))
        mutations.clear()

        val idA = UUID.randomUUID()
        val idB = UUID.randomUUID()
        val payloadA = buildJsonObject {
            put("title", "同步A")
            put("date", 2_500_120_000.0)
            put("reminderLead", 30)
            put("createdAt", 2_500_000_000.0)
        }
        val payloadB = buildJsonObject {
            put("title", "同步B")
            put("date", 2_600_120_000.0)
            put("createdAt", 2_600_000_000.0)
        }
        store.applyRecords(
            listOf(
                SyncRecord(idA.toString(), "device-2", 2_500_000_000.0, null, payloadA),
                SyncRecord(idB.toString(), "device-3", 2_600_000_000.0, null, payloadB),
            ),
        )

        // 本地不在合并结果中的记录被移除；存活集 = 合并结果全集。
        assertTrue(localOnly.id.toString() !in store.liveIds())
        assertEquals(setOf(idA.toString(), idB.toString()), store.liveIds())
        assertEquals(2, store.events.value.size)

        val eventA = requireNotNull(store.event(idA))
        assertEquals("同步A", eventA.title)
        assertEquals(2_500_120_000.0, eventA.date, 0.0)
        assertEquals(CalendarReminderLead.THIRTY_MINUTES, eventA.reminderLead)
        val eventB = requireNotNull(store.event(idB))
        assertNull(eventB.reminderLead)

        // 回程：buildRecord 再生成的 payload 与原始一致（字段名/类型/顺序无关语义相同）。
        assertEquals(
            payloadA,
            store.buildRecord(idA.toString(), RecordMeta("device-9", 1.0), isTombstone = false).payload,
        )

        // apply 是合并路径，不触发用户写戳。
        assertTrue(mutations.isEmpty())
        // 应用后照常持久化。
        assertEquals(2, storage.events.size)
    }

    @Test
    fun applyRecordsIsLenientToUnknownLeadAndBadIds() {
        val goodId = UUID.randomUUID()
        val goodPayload = buildJsonObject {
            put("title", "合法事件")
            put("date", 1.0)
            put("reminderLead", 7) // 认不出的提前量 → 按不提醒读取
            put("createdAt", 2.0)
        }
        val missingTitlePayload = buildJsonObject {
            put("date", 1.0)
            put("createdAt", 2.0)
        }
        store.applyRecords(
            listOf(
                SyncRecord(goodId.toString(), "d", 1.0, null, goodPayload),
                SyncRecord("e1", "d", 1.0, null, goodPayload), // 非 UUID id → 跳过
                SyncRecord(UUID.randomUUID().toString(), "d", 1.0, null, missingTitlePayload),
            ),
        )

        assertEquals(setOf(goodId.toString()), store.liveIds())
        val event = requireNotNull(store.event(goodId))
        assertNull("未知提前量按不提醒读取", event.reminderLead)
    }

    @Test
    fun applyRecordsOfSharedFixtureMaterializesDentistEvent() {
        val loader = requireNotNull(javaClass.classLoader)
        val url = requireNotNull(loader.getResource("fixtures/sync/02-mac-to-phone-full.json"))
        // fixture 结构为 {name, local, remote, merged}；应用侧入口是合并结果。
        val root = JsonCodec.json.parseToJsonElement(url.readBytes().decodeToString())
            as kotlinx.serialization.json.JsonObject
        val envelope = JsonCodec.json.decodeFromJsonElement(
            SyncEnvelope.serializer(),
            root.getValue("merged"),
        )
        val records = envelope.datasets.getValue("calendar.events").records

        store.applyRecords(records)

        val event = requireNotNull(
            store.event(UUID.fromString("e1111111-1111-1111-1111-111111111111")),
        )
        assertEquals("牙医", event.title)
        assertEquals(1_500_120_000.0, event.date, 0.0)
        assertEquals(CalendarReminderLead.FIFTEEN_MINUTES, event.reminderLead)
        assertEquals(1_500_000.0, event.createdAt, 0.0)

        // buildRecord 回程与 fixture 原始 payload 语义一致（协议 §9：解析后对齐比较，
        // 字面量记法差异不算——Kotlin Double 落盘可能写成科学计数法 1.50012E9）。
        val fixtureRecord = records.single()
        val rebuilt = store.buildRecord(
            fixtureRecord.id,
            RecordMeta("device-9", 1.0),
            isTombstone = false,
        ).payload
        assertEquals(fixtureRecord.payload.keys, rebuilt.keys)
        assertEquals("牙医", rebuilt.getValue("title").jsonPrimitive.content)
        assertEquals(1_500_120_000.0, rebuilt.getValue("date").jsonPrimitive.double, 0.0)
        assertEquals(15, rebuilt.getValue("reminderLead").jsonPrimitive.int)
        assertEquals(1_500_000.0, rebuilt.getValue("createdAt").jsonPrimitive.double, 0.0)
    }

    // ---- 排期规则 ----

    @Test
    fun pastAndReminderlessEventsAreNeverScheduled() {
        requireNotNull(store.addEvent("过去的事", nowSeconds - 100.0, CalendarReminderLead.FIVE_MINUTES))
        requireNotNull(store.addEvent("未来的事", nowSeconds + 100.0, reminderLead = null))
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun atTimeReminderFiresExactlyAtEventDate() {
        val event = requireNotNull(store.addEvent("准时", nowSeconds + 600.0, CalendarReminderLead.AT_TIME))
        assertEquals(nowSeconds + 600.0, scheduler.scheduled.single().fireSeconds, 0.0)
        assertEquals(event.id, scheduler.scheduled.single().eventID)
    }

    @Test
    fun reminderSchedulingIsCappedAtSixtyUpcomingEvents() {
        repeat(61) { index ->
            requireNotNull(
                store.addEvent(
                    title = "事件$index",
                    date = nowSeconds + 3_600 + index * 60.0,
                    reminderLead = CalendarReminderLead.AT_TIME,
                ),
            )
        }
        // 记录型假排期器会累积历次重排；清零后做一次受控重排，验证 60 条上限。
        scheduler.scheduled.clear()
        store.rescheduleAllReminders()

        assertEquals(CalendarEventStore.MAXIMUM_SCHEDULED_REMINDERS, scheduler.scheduled.size)
        // 取最早的 60 条，按触发时刻升序。
        val fireDates = scheduler.scheduled.map { it.fireSeconds }
        assertEquals(fireDates.sorted(), fireDates)
        assertEquals(nowSeconds + 3_600, fireDates.first(), 0.0)
    }

    @Test
    fun storeReloadsPersistedEventsAndReschedulesOnConstruction() {
        // 两天后的事件 + 提前 1 天提醒 → fire = date - 86400，仍在未来。
        requireNotNull(store.addEvent("重启后", nowSeconds + 2 * 86_400.0, CalendarReminderLead.ONE_DAY))

        val freshScheduler = RecordingScheduler()
        val freshStore = CalendarEventStore(storage, freshScheduler) { nowSeconds }

        assertEquals(1, freshStore.events.value.size)
        assertEquals("重启后", freshStore.events.value.single().title)
        assertEquals(1, freshScheduler.scheduled.size)
        assertEquals(nowSeconds + 2 * 86_400.0 - 86_400, freshScheduler.scheduled.single().fireSeconds, 0.0)
    }

    // ---- events.json 编解码 ----

    @Test
    fun eventFileCodecRoundTripsAndKeepsMacFieldNames() {
        val event = LumaCalendarEvent(
            id = UUID.fromString("e1111111-1111-1111-1111-111111111111"),
            title = "牙医",
            date = 1_500_120_000.0,
            reminderLead = CalendarReminderLead.FIFTEEN_MINUTES,
            createdAt = 1_500_000.000,
        )
        val bytes = EventFileCodec.encode(listOf(event))
        val decoded = requireNotNull(EventFileCodec.decode(bytes))
        assertEquals(listOf(event), decoded)

        // 落盘对象字段名与 Mac 完全一致（id + payload 四字段）。
        val array = JsonCodec.json.decodeFromString(
            kotlinx.serialization.json.JsonArray.serializer(),
            bytes.decodeToString(),
        )
        val obj = array.single() as? JsonObject ?: error("数组元素必须是对象")
        assertEquals(setOf("id", "title", "date", "reminderLead", "createdAt"), obj.keys)
        assertEquals("e1111111-1111-1111-1111-111111111111", obj.getValue("id").jsonPrimitive.content)
        assertEquals(1_500_120_000.0, obj.getValue("date").jsonPrimitive.double, 0.0)
    }

    @Test
    fun eventFileCodecSkipsCorruptEntriesButFailsOnGarbageFile() {
        val good = LumaCalendarEvent(
            id = UUID.randomUUID(),
            title = "好的",
            date = 1.0,
            reminderLead = null,
            createdAt = 2.0,
        )

        // 坏条目跳过，好条目保留（encode 产出的是数组，取其单个对象内联）。
        val goodJson = String(EventFileCodec.encode(listOf(good)), Charsets.UTF_8)
            .removeSurrounding("[", "]")
        val mixed = """[
            {"id": "not-a-uuid", "title": "x", "date": 1.0, "createdAt": 2.0},
            $goodJson,
            {"title": "缺id", "date": 1.0, "createdAt": 2.0}
        ]"""
        assertEquals(listOf(good), requireNotNull(EventFileCodec.decode(mixed.toByteArray())))

        // 整体损坏 → null（FileStore 用默认值兜底）。
        assertNull(EventFileCodec.decode("not json".toByteArray()))
    }

    // ---- 其它契约 ----

    @Test
    fun datasetKeyAndEnvelopeEligibility() {
        assertEquals("calendar.events", store.datasetKey)
        assertTrue(store.eligibleForEnvelope())
    }

    @Test
    fun eventsOnFiltersByStartOfDay() {
        val day = CalendarData.secondsToMillis(nowSeconds + 86_400.0) // 明天
        val early = CalendarData.date(onDay = day, hour = 8, minute = 0)
        val late = CalendarData.date(onDay = day, hour = 22, minute = 30)
        requireNotNull(store.addEvent("早", CalendarData.millisToSeconds(early), null))
        requireNotNull(store.addEvent("晚", CalendarData.millisToSeconds(late), null))
        requireNotNull(store.addEvent("别的一天", nowSeconds + 100.0, null))

        val events = store.eventsOn(day)
        assertEquals(listOf("早", "晚"), events.map { it.title })
    }
}
