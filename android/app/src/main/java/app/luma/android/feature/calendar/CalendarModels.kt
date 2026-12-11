package app.luma.android.feature.calendar

import app.luma.android.core.l10n.L10n
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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
 * 本地日历事件（移植 Mac 端 LumaCalendarEvent）。
 *
 * - [date]/[createdAt]：epoch 秒（Double，毫秒精度）——与同步协议 §5 payload 同单位；
 * - JSON 落盘字段名与 Mac 完全一致：id/title/date/reminderLead/createdAt。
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
) {
    /** 提醒触发时刻（epoch 秒）；无提醒配置返回 null。 */
    val reminderFireDate: Double?
        get() = reminderLead?.let { lead -> date - lead.timeIntervalSeconds }

    fun dateMillis(): Long = CalendarData.secondsToMillis(date)
    fun createdAtMillis(): Long = CalendarData.secondsToMillis(createdAt)
}

/** 协议 §5 calendar.events payload 编解码（本地 events.json 与同步 payload 共用同一实现）。 */
object EventCodec {

    fun buildPayload(event: LumaCalendarEvent): JsonObject = buildMap {
        put("title", JsonPrimitive(event.title))
        put("date", JsonPrimitive(event.date))
        // null=不提醒：不写字段（与 Mac encodeIfPresent 语义一致）。
        event.reminderLead?.let { put("reminderLead", JsonPrimitive(it.minutes)) }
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
            LumaCalendarEvent(
                id = id,
                title = title,
                date = date,
                reminderLead = reminderLead,
                createdAt = createdAt,
            )
        } catch (error: Exception) {
            null
        }
    }
}
