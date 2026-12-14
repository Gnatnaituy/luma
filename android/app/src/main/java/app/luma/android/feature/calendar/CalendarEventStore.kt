package app.luma.android.feature.calendar

import android.content.Context
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.l10n.L10n
import app.luma.android.core.store.FileStore
import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncRecord
import app.luma.android.sync.SyncableStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/** 事件持久化接口：生产落盘 events.json（FileStore），JVM 测试用内存实现。 */
interface CalendarEventStorage {
    fun readEvents(): List<LumaCalendarEvent>
    fun writeEvents(events: List<LumaCalendarEvent>)
}

/** events.json 编解码：数组元素 = {id, title, date, reminderLead?, createdAt}，逐条宽松解码。 */
object EventFileCodec {

    fun encode(events: List<LumaCalendarEvent>): ByteArray {
        val array = JsonArray(
            events.map { event ->
                JsonObject(
                    mapOf("id" to JsonPrimitive(event.id.toString())) + EventCodec.buildPayload(event),
                )
            },
        )
        return array.toString().encodeToByteArray()
    }

    /** 整体不是 JSON 数组时返回 null（FileStore 会用默认值兜底）；个别坏条目跳过。 */
    fun decode(bytes: ByteArray): List<LumaCalendarEvent>? {
        return try {
            val array = JsonCodec.json.decodeFromString(
                JsonArray.serializer(),
                bytes.decodeToString(),
            )
            array.mapNotNull { element ->
                val payload = element as? JsonObject ?: return@mapNotNull null
                val id = payload["id"]?.let { it as? JsonPrimitive }?.content
                    ?.let { value -> runCatching { UUID.fromString(value) }.getOrNull() }
                    ?: return@mapNotNull null
                EventCodec.eventFromPayload(id, payload)
            }
        } catch (error: Exception) {
            null
        }
    }
}

/** FileStore 持久化实现：filesDir/luma/events.json，原子写。 */
class FileEventStorage(context: Context) :
    FileStore<List<LumaCalendarEvent>>(context, CalendarEventStore.FILE_NAME),
    CalendarEventStorage {

    override fun encode(value: List<LumaCalendarEvent>): ByteArray = EventFileCodec.encode(value)

    override fun decode(bytes: ByteArray): List<LumaCalendarEvent>? = EventFileCodec.decode(bytes)

    override fun readEvents(): List<LumaCalendarEvent> = load(emptyList())

    override fun writeEvents(events: List<LumaCalendarEvent>) {
        save(events)
    }
}

/**
 * 本地日历事件的唯一存储与提醒排期入口（移植 Mac 端 CalendarEventStore）。
 *
 * - 事件只写本机 events.json，不读写系统日历；
 * - 同步契约 §3.6：datasetKey = "calendar.events"，增删改后回调 [onMutation]；
 * - 提醒通过 [CalendarReminderScheduling]（AlarmManager）排期，重启后由
 *   CalendarBootReceiver 重排。
 */
class CalendarEventStore(
    private val storage: CalendarEventStorage,
    private val scheduler: CalendarReminderScheduling,
    private val now: () -> Double = { System.currentTimeMillis() / 1000.0 },
) : SyncableStore {

    /** 生产装配入口：AppGraph/开机广播用（FileStore 落盘 + AlarmManager 排期）。 */
    constructor(context: Context) : this(
        storage = FileEventStorage(context),
        scheduler = AlarmReminderScheduler(context),
    )

    private val _events = MutableStateFlow<List<LumaCalendarEvent>>(emptyList())
    val events: StateFlow<List<LumaCalendarEvent>> = _events.asStateFlow()

    private var current: List<LumaCalendarEvent> = emptyList()

    init {
        current = sorted(storage.readEvents())
        _events.value = current
        rescheduleAllReminders()
    }

    // ---- 查询 ----

    /**
     * 指定日（epoch 毫秒，取当天 0 点比较）命中的事件：含重复事件按规则展开后的发生，
     * 按发生时刻升序（同一时刻保持事件列表顺序）。非重复事件与旧行为一致。
     */
    fun occurrencesOn(dayMillis: Long): List<CalendarOccurrence> =
        CalendarRecurrenceExpander.occurrencesOn(current, dayMillis)

    /** 指定日命中的事件（含重复事件展开）；需要发生时刻/是否重复实例时用 [occurrencesOn]。 */
    fun eventsOn(dayMillis: Long): List<LumaCalendarEvent> =
        occurrencesOn(dayMillis).map { it.event }

    /** 区间内按天的事件计数（含重复事件展开；key = 当天 0 点毫秒），月视图圆点用。 */
    fun occurrenceCountsByDay(rangeStartMillis: Long, rangeEndMillis: Long): Map<Long, Int> =
        CalendarRecurrenceExpander.occurrencesByDay(current, rangeStartMillis, rangeEndMillis)
            .mapValues { (_, occurrences) -> occurrences.size }

    fun event(id: UUID): LumaCalendarEvent? = current.firstOrNull { it.id == id }

    // ---- 修改（每个增/删/改都触发 onMutation 契约 §3.6） ----

    /** 新建事件；标题去空白后为空则拒绝。 */
    fun addEvent(
        title: String,
        date: Double,
        reminderLead: CalendarReminderLead?,
        recurrence: CalendarRecurrence? = null,
    ): LumaCalendarEvent? {
        val value = normalizedTitle(title) ?: return null
        val event = LumaCalendarEvent(
            id = UUID.randomUUID(),
            title = value,
            date = date,
            reminderLead = reminderLead,
            createdAt = now(),
            recurrence = recurrence,
        )
        current = current + event
        commit(changed = setOf(event.id.toString()), removed = emptySet(), extraCanceled = emptyList())
        return event
    }

    /** 更新事件；不存在或标题为空返回 false。 */
    fun updateEvent(
        id: UUID,
        title: String,
        date: Double,
        reminderLead: CalendarReminderLead?,
        recurrence: CalendarRecurrence? = null,
    ): Boolean {
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return false
        val value = normalizedTitle(title) ?: return false
        current = current.toMutableList().apply {
            set(
                index,
                LumaCalendarEvent(
                    id = id,
                    title = value,
                    date = date,
                    reminderLead = reminderLead,
                    createdAt = current[index].createdAt,
                    recurrence = recurrence,
                ),
            )
        }
        commit(changed = setOf(id.toString()), removed = emptySet(), extraCanceled = emptyList())
        return true
    }

    /** 删除事件并取消其提醒；不存在返回 false。 */
    fun removeEvent(id: UUID): Boolean {
        val event = current.firstOrNull { it.id == id } ?: return false
        current = current.filterNot { it.id == id }
        commit(changed = emptySet(), removed = setOf(id.toString()), extraCanceled = listOf(event.id))
        return true
    }

    /** 持久化 + 发布 + 写戳回调 + 提醒重建。 */
    private fun commit(
        changed: Set<String>,
        removed: Set<String>,
        extraCanceled: List<UUID>,
    ) {
        current = sorted(current)
        storage.writeEvents(current)
        _events.value = current
        onMutation?.invoke(datasetKey, changed, removed)
        rescheduleAllReminders(extraCanceled)
    }

    private fun sorted(values: List<LumaCalendarEvent>): List<LumaCalendarEvent> =
        values.sortedWith(compareBy({ it.date }, { it.createdAt }))

    private fun normalizedTitle(title: String): String? {
        val value = title.trim()
        return value.ifEmpty { null }
    }

    // ---- SyncableStore 契约 §3.6 ----

    override val datasetKey: String get() = DATASET_KEY

    override fun liveIds(): Set<String> = current.map { it.id.toString() }.toSet()

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord {
        val payload = if (isTombstone) {
            emptyJsonObject
        } else {
            current.firstOrNull { it.id.toString() == id }
                ?.let(EventCodec::buildPayload)
                ?: emptyJsonObject
        }
        return SyncRecord(
            id = id,
            deviceId = meta.deviceId,
            updatedAt = meta.updatedAt,
            deletedAt = meta.deletedAt,
            payload = payload,
        )
    }

    /** 应用合并结果中的存活记录全集（协议 §6 应用路径）：全量替换 + 持久化 + 提醒重建。 */
    override fun applyRecords(records: List<SyncRecord>) {
        val decoded = records.mapNotNull { record ->
            val id = runCatching { UUID.fromString(record.id) }.getOrNull() ?: return@mapNotNull null
            EventCodec.eventFromPayload(id, record.payload)
        }
        current = sorted(decoded)
        storage.writeEvents(current)
        _events.value = current
        rescheduleAllReminders()
    }

    override fun eligibleForEnvelope(): Boolean = true

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)? = null

    // ---- 提醒排期 ----

    /** 重建全部待发提醒（启动/重启/修改事件后调用，清掉已删除事件的遗留闹钟）。 */
    fun rescheduleAllReminders(extraCanceled: List<UUID> = emptyList()) {
        if (extraCanceled.isNotEmpty()) scheduler.cancel(extraCanceled)
        val liveIds = current.map { it.id }
        if (liveIds.isNotEmpty()) scheduler.cancel(liveIds)
        current.asSequence()
            .mapNotNull(::scheduledReminderFor)
            .sortedBy { it.fireSeconds }
            .take(MAXIMUM_SCHEDULED_REMINDERS)
            .forEach(scheduler::schedule)
    }

    /**
     * 组装一条待排期提醒；提醒时刻已过的事件不排（文案在此组装，排期实现不关心本地化）。
     *
     * 重复事件只按首次发生 `date` 排期（每个事件一条闹钟；后续发生不重复提醒，
     * 与 Android 单事件 PendingIntent 模型一致；重复发生的展示由 [CalendarRecurrenceExpander] 展开）。
     */
    private fun scheduledReminderFor(event: LumaCalendarEvent): CalendarScheduledReminder? {
        val lead = event.reminderLead ?: return null
        val fireSeconds = event.reminderFireDate ?: return null
        if (fireSeconds <= now()) return null
        val dateText = CalendarData.shortDateTimeText(event.dateMillis())
        val body = if (lead == CalendarReminderLead.AT_TIME) {
            L10n.t(zh = "现在开始 · $dateText", en = "Starting now · $dateText")
        } else {
            val offset = lead.offsetDescription
            L10n.t(zh = "$offset · $dateText", en = "$offset · $dateText")
        }
        return CalendarScheduledReminder(
            eventID = event.id,
            fireSeconds = fireSeconds,
            title = event.title,
            subtitle = L10n.t(zh = "Luma 日历", en = "Luma Calendar"),
            body = body,
        )
    }

    companion object {
        const val FILE_NAME = "events.json"

        /** 闹钟排期上限：更远的事件保留在日历里，重建排期时再补上。 */
        const val MAXIMUM_SCHEDULED_REMINDERS = 60

        const val DATASET_KEY = "calendar.events"

        private val emptyJsonObject: JsonObject = JsonObject(emptyMap())
    }
}
