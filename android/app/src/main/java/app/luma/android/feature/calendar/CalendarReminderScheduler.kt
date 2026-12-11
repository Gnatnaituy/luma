package app.luma.android.feature.calendar

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import app.luma.android.core.l10n.L10n
import java.util.UUID

/** 一条待排期的提醒（文案已组装好，排期实现只管投递时机与取消）。 */
data class CalendarScheduledReminder(
    val eventID: UUID,
    /** epoch 秒。 */
    val fireSeconds: Double,
    val title: String,
    val subtitle: String,
    val body: String,
)

/** 提醒排期注入点：真实实现走 [AlarmReminderScheduler]，测试用记录型假实现。 */
interface CalendarReminderScheduling {
    fun schedule(reminder: CalendarScheduledReminder)
    fun cancel(eventIds: List<UUID>)
}

/** 通知渠道（minSdk 26 ≥ O，渠道 API 恒可用）。 */
object CalendarReminderChannels {
    const val CHANNEL_ID = "calendar_reminders"

    /** 幂等创建：排期与投递两侧都调用，防止渠道被系统或用户清除后通知静默丢弃。 */
    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            L10n.t(zh = "日历提醒", en = "Calendar Reminders"),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = L10n.t(
                zh = "日历事件到期提醒",
                en = "Reminders for upcoming calendar events",
            )
        }
        manager.createNotificationChannel(channel)
    }
}

/**
 * AlarmManager 提醒排期（移植 Mac 端 SystemCalendarReminderScheduler）。
 *
 * - `setExactAndAllowWhileIdle`：Android 12+ 先查 `canScheduleExactAlarms`，
 *   未授权时降级为 `setAndAllowWhileIdle`（非精确），不发起授权请求、不产生请求循环；
 * - 每个事件一个 PendingIntent（requestCode = eventId hash），
 *   删除/变更时按事件取消；
 * - 提醒文案在排期时已组装进 Intent extras，投递侧无需再读存储。
 */
class AlarmReminderScheduler(private val context: Context) : CalendarReminderScheduling {

    override fun schedule(reminder: CalendarScheduledReminder) {
        CalendarReminderChannels.ensure(context)
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val fireMillis = (reminder.fireSeconds * MILLIS_PER_SECOND).toLong()
        val pendingIntent = pendingIntent(reminder)

        val exactAllowed =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        if (exactAllowed) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireMillis, pendingIntent)
        } else {
            // 用户未授予精确闹钟：降级为非精确闹钟，静默继续。
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireMillis, pendingIntent)
        }
    }

    override fun cancel(eventIds: List<UUID>) {
        if (eventIds.isEmpty()) return
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        for (id in eventIds) {
            // 与排期时的 Intent action/component/requestCode 一致即可匹配（extras 不参与相等性）。
            manager.cancel(pendingIntent(id))
        }
    }

    private fun pendingIntent(reminder: CalendarScheduledReminder): PendingIntent =
        buildPendingIntent(requestCode(reminder.eventID)) {
            putExtra(EXTRA_EVENT_ID, reminder.eventID.toString())
            putExtra(EXTRA_TITLE, reminder.title)
            putExtra(EXTRA_SUBTITLE, reminder.subtitle)
            putExtra(EXTRA_BODY, reminder.body)
        }

    private fun pendingIntent(id: UUID): PendingIntent =
        buildPendingIntent(requestCode(id)) {}

    private fun buildPendingIntent(
        requestCode: Int,
        configure: Intent.() -> Unit,
    ): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            }
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_REMINDER
            configure()
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private fun requestCode(id: UUID): Int = id.hashCode()

    companion object {
        const val ACTION_REMINDER = "app.luma.android.feature.calendar.action.REMINDER"
        const val EXTRA_EVENT_ID = "luma.calendar.extra.EVENT_ID"
        const val EXTRA_TITLE = "luma.calendar.extra.TITLE"
        const val EXTRA_SUBTITLE = "luma.calendar.extra.SUBTITLE"
        const val EXTRA_BODY = "luma.calendar.extra.BODY"
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}
