package app.luma.android.feature.calendar

import app.luma.android.core.l10n.L10n
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * 事件提醒的提前量（移植 Mac 端 CalendarReminderLead）。
 *
 * 原始值是提前的分钟数，0 表示事件开始时提醒。
 */
enum class CalendarReminderLead(val minutes: Int) {
    AT_TIME(0),
    FIVE_MINUTES(5),
    FIFTEEN_MINUTES(15),
    THIRTY_MINUTES(30),
    ONE_HOUR(60),
    ONE_DAY(1_440),
    ;

    val timeIntervalSeconds: Double get() = minutes * 60.0

    val title: String
        get() = when (this) {
            AT_TIME -> L10n.t(zh = "准时", en = "At Time")
            FIVE_MINUTES -> L10n.t(zh = "提前 5 分钟", en = "5 Minutes Before")
            FIFTEEN_MINUTES -> L10n.t(zh = "提前 15 分钟", en = "15 Minutes Before")
            THIRTY_MINUTES -> L10n.t(zh = "提前 30 分钟", en = "30 Minutes Before")
            ONE_HOUR -> L10n.t(zh = "提前 1 小时", en = "1 Hour Before")
            ONE_DAY -> L10n.t(zh = "提前 1 天", en = "1 Day Before")
        }

    /** 通知正文里的相对描述。 */
    val offsetDescription: String
        get() = when (this) {
            AT_TIME -> L10n.t(zh = "现在开始", en = "Starting now")
            FIVE_MINUTES -> L10n.t(zh = "5 分钟后开始", en = "Starts in 5 minutes")
            FIFTEEN_MINUTES -> L10n.t(zh = "15 分钟后开始", en = "Starts in 15 minutes")
            THIRTY_MINUTES -> L10n.t(zh = "30 分钟后开始", en = "Starts in 30 minutes")
            ONE_HOUR -> L10n.t(zh = "1 小时后开始", en = "Starts in 1 hour")
            ONE_DAY -> L10n.t(zh = "1 天后开始", en = "Starts in 1 day")
        }

    companion object {
        /** 认不出的提前量按 null（不提醒）读取，别让整条事件报废（与 Mac 一致）。 */
        fun fromMinutes(minutes: Int?): CalendarReminderLead? =
            entries.firstOrNull { it.minutes == minutes }
    }
}

/**
 * 事件重复规则（同步协议 §5 `calendar.events.recurrence`，可选字段）。
 *
 * 取值与 Mac 端一致：`daily` / `weekly` / `monthly` / `yearly`；缺省或未知取值表示不重复。
 * 重复从事件 `date` 当天开始向未来展开（不设结束日期），`date` 的本地时/分沿用。
 */
enum class CalendarRecurrence(val wireValue: String) {
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    YEARLY("yearly"),
    ;

    val title: String
        get() = when (this) {
            DAILY -> L10n.t(zh = "每天", en = "Daily")
            WEEKLY -> L10n.t(zh = "每周", en = "Weekly")
            MONTHLY -> L10n.t(zh = "每月", en = "Monthly")
            YEARLY -> L10n.t(zh = "每年", en = "Yearly")
        }

    companion object {
        /** 缺省/未知/非字符串取值返回 null（前向兼容：按不重复读取，不丢弃整条事件）。 */
        fun fromWire(value: String?): CalendarRecurrence? {
            val normalized = value?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

/**
 * 本地日历事件（移植 Mac 端 LumaCalendarEvent）。
 *
 * - [date]/[createdAt]：epoch 秒（Double，毫秒精度）——与同步协议 §5 payload 同单位；
 * - JSON 落盘字段名与 Mac 完全一致：id/title/date/reminderLead/createdAt，
 *   可选 `recurrence`（同步协议 §5，缺省=不重复）。
 */
data class LumaCalendarEvent(
    val id: UUID,
    val title: String,
    /** epoch 秒。 */
    val date: Double,
    /** null 表示只记录事件、不发送提醒。 */
    val reminderLead: CalendarReminderLead?,
    /** epoch 秒。 */
    val createdAt: Double,
    /** 可选重复规则；null 表示一次性事件（旧版 payload 没有该字段）。 */
    val recurrence: CalendarRecurrence? = null,
) {
    /** 提醒触发时刻（epoch 秒）；无提醒配置返回 null。 */
    val reminderFireDate: Double?
        get() = reminderLead?.let { lead -> date - lead.timeIntervalSeconds }

    fun dateMillis(): Long = CalendarData.secondsToMillis(date)
    fun createdAtMillis(): Long = CalendarData.secondsToMillis(createdAt)
}

/** 重复事件展开后的一次发生：沿用原事件的标题/提醒/重复规则，仅发生时刻不同。 */
data class CalendarOccurrence(
    val event: LumaCalendarEvent,
    /** 本次发生的时刻（epoch 毫秒）；非重复事件等于 `event.dateMillis()`。 */
    val dateMillis: Long,
) {
    /** 是否为重复事件在非首次日期上的发生（用于提示「修改/删除作用于整个系列」）。 */
    val isRecurringInstance: Boolean
        get() = CalendarData.startOfDay(dateMillis) != CalendarData.startOfDay(event.dateMillis())
}

/**
 * 重复事件展开（纯函数，JVM 可测；协议 §5 `calendar.events.recurrence`）。
 *
 * - 只向首次发生 `date` 当天及之后展开，不设结束日期；
 * - 发生时刻沿用 `date` 的本地时/分/秒（跨夏令时仍保持本地钟点）；
 * - `daily` 每天；`weekly` 每 7 天同一星期；`monthly` 每月同一日（当月没有该日则跳过，
 *   如 1/31 → 3/31，2 月不补 28/29）；`yearly` 每年同月同日（2/29 仅在闰年出现）；
 * - 非重复事件只在 `date` 所在日命中一次。
 */
object CalendarRecurrenceExpander {

    /** 某天是否命中（非重复事件按首次发生日判断）。 */
    fun occursOn(event: LumaCalendarEvent, dayMillis: Long): Boolean =
        occurrencesOn(event, dayMillis).isNotEmpty()

    /** 某天命中的发生时刻（epoch 毫秒，升序；非重复/重复规则下最多 1 个）。 */
    fun occurrencesOn(event: LumaCalendarEvent, dayMillis: Long): List<Long> {
        val day = CalendarData.startOfDay(dayMillis)
        val baseDateMillis = event.dateMillis()
        val baseDay = CalendarData.startOfDay(baseDateMillis)
        val recurrence = event.recurrence
        if (recurrence == null) {
            return if (baseDay == day) listOf(baseDateMillis) else emptyList()
        }
        if (day < baseDay) return emptyList()
        if (!matchesPattern(recurrence, baseDateMillis, day)) return emptyList()
        val occurrence = if (day == baseDay) baseDateMillis else occurrenceMillisAt(event, day)
        return listOf(occurrence)
    }

    /** 某天全部事件的发生（含重复事件展开），按发生时刻升序；同一时刻保持传入事件顺序。 */
    fun occurrencesOn(events: List<LumaCalendarEvent>, dayMillis: Long): List<CalendarOccurrence> {
        val result = ArrayList<CalendarOccurrence>()
        for (event in events) {
            for (millis in occurrencesOn(event, dayMillis)) {
                result.add(CalendarOccurrence(event, millis))
            }
        }
        return result.sortedBy { it.dateMillis }
    }

    /**
     * 区间 [rangeStartMillis, rangeEndMillis]（按本地日包含首尾整天）内按天聚合的发生列表，
     * key = 当天 0 点 epoch 毫秒，按日期升序；供月视图/周视图圆点与事件计数使用。
     */
    fun occurrencesByDay(
        events: List<LumaCalendarEvent>,
        rangeStartMillis: Long,
        rangeEndMillis: Long,
    ): Map<Long, List<CalendarOccurrence>> {
        val startDay = CalendarData.startOfDay(rangeStartMillis)
        val endDay = CalendarData.startOfDay(rangeEndMillis)
        if (endDay < startDay) return emptyMap()
        val zone = ZoneId.systemDefault()
        val endDate = Instant.ofEpochMilli(endDay).atZone(zone).toLocalDate()
        val grouped = HashMap<Long, MutableList<CalendarOccurrence>>()
        for (event in events) {
            val baseDateMillis = event.dateMillis()
            val baseDay = CalendarData.startOfDay(baseDateMillis)
            val recurrence = event.recurrence
            if (recurrence == null) {
                if (baseDay in startDay..endDay) {
                    grouped.getOrPut(baseDay) { ArrayList() }.add(CalendarOccurrence(event, baseDateMillis))
                }
                continue
            }
            // 从区间起点与首次发生的较晚者开始逐日扫描，避免回扫很久以前的历史。
            var cursorDate = Instant.ofEpochMilli(maxOf(baseDay, startDay)).atZone(zone).toLocalDate()
            while (!cursorDate.isAfter(endDate)) {
                val cursorDay = cursorDate.atStartOfDay(zone).toInstant().toEpochMilli()
                if (matchesPattern(recurrence, baseDateMillis, cursorDay)) {
                    val millis = if (cursorDay == baseDay) baseDateMillis else occurrenceMillisAt(event, cursorDay)
                    grouped.getOrPut(cursorDay) { ArrayList() }.add(CalendarOccurrence(event, millis))
                }
                cursorDate = cursorDate.plusDays(1)
            }
        }
        val result = LinkedHashMap<Long, List<CalendarOccurrence>>()
        for (day in grouped.keys.sorted()) {
            result[day] = grouped.getValue(day).sortedBy { it.dateMillis }
        }
        return result
    }

    /** 重复规则是否在候选日命中（调用方已保证候选日不早于首次发生日）。 */
    private fun matchesPattern(
        recurrence: CalendarRecurrence,
        baseDateMillis: Long,
        dayStartMillis: Long,
    ): Boolean {
        val zone = ZoneId.systemDefault()
        val baseDate = Instant.ofEpochMilli(baseDateMillis).atZone(zone).toLocalDate()
        val dayDate: LocalDate = Instant.ofEpochMilli(dayStartMillis).atZone(zone).toLocalDate()
        if (dayDate.isBefore(baseDate)) return false
        return when (recurrence) {
            CalendarRecurrence.DAILY -> true
            CalendarRecurrence.WEEKLY -> ChronoUnit.DAYS.between(baseDate, dayDate) % 7L == 0L
            CalendarRecurrence.MONTHLY -> dayDate.dayOfMonth == baseDate.dayOfMonth
            CalendarRecurrence.YEARLY ->
                dayDate.monthValue == baseDate.monthValue && dayDate.dayOfMonth == baseDate.dayOfMonth
        }
    }

    /** 把首次发生的本地时刻搬到 [dayStartMillis] 当天（保持本地时/分/秒）。 */
    private fun occurrenceMillisAt(event: LumaCalendarEvent, dayStartMillis: Long): Long {
        val zone = ZoneId.systemDefault()
        val baseTime = Instant.ofEpochMilli(event.dateMillis()).atZone(zone).toLocalTime()
        val targetDate = Instant.ofEpochMilli(dayStartMillis).atZone(zone).toLocalDate()
        return targetDate.atTime(baseTime).atZone(zone).toInstant().toEpochMilli()
    }
}

/** 协议 §5 calendar.events payload 编解码（本地 events.json 与同步 payload 共用同一实现）。 */
object EventCodec {

    fun buildPayload(event: LumaCalendarEvent): JsonObject = buildMap {
        put("title", JsonPrimitive(event.title))
        put("date", JsonPrimitive(event.date))
        // null=不提醒：不写字段（与 Mac encodeIfPresent 语义一致）。
        event.reminderLead?.let { put("reminderLead", JsonPrimitive(it.minutes)) }
        // 缺省=不重复：不写字段（与 Mac encodeIfPresent 语义一致，旧 payload 无此字段）。
        event.recurrence?.let { put("recurrence", JsonPrimitive(it.wireValue)) }
        put("createdAt", JsonPrimitive(event.createdAt))
    }.let(::JsonObject)

    /**
     * 由 payload 解出事件；字段缺失或类型不符返回 null。
     * 未知字段一律忽略（协议 §4 前向兼容）。
     */
    fun eventFromPayload(id: UUID, payload: JsonObject): LumaCalendarEvent? {
        return try {
            val title = payload["title"]?.jsonPrimitive?.content ?: return null
            val date = payload["date"]?.jsonPrimitive?.doubleOrNull ?: return null
            val createdAt = payload["createdAt"]?.jsonPrimitive?.doubleOrNull ?: return null
            val reminderLead = CalendarReminderLead.fromMinutes(
                (payload["reminderLead"] as? JsonPrimitive)?.intOrNull,
            )
            // 未知/非字符串取值按不重复读取（前向兼容）；缺省字段同样为 null。
            val recurrence = CalendarRecurrence.fromWire(
                (payload["recurrence"] as? JsonPrimitive)
                    ?.takeUnless { it is JsonNull }
                    ?.contentOrNull,
            )
            LumaCalendarEvent(
                id = id,
                title = title,
                date = date,
                reminderLead = reminderLead,
                createdAt = createdAt,
                recurrence = recurrence,
            )
        } catch (error: Exception) {
            null
        }
    }
}
