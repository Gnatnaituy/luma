package app.luma.android.feature.calendar

import android.Manifest
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.app.PendingIntent

/**
 * 提醒投递 receiver（manifest 注册，App 未运行时闹钟照样投递）。
 *
 * 通知文案在排期时已组装进 Intent extras；此处只负责建渠道、发通知。
 * Android 13+ 未授予 POST_NOTIFICATIONS 时静默跳过（闹钟本身仍照常触发）。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmReminderScheduler.ACTION_REMINDER) return
        val eventId = intent.getStringExtra(AlarmReminderScheduler.EXTRA_EVENT_ID) ?: return
        val title = intent.getStringExtra(AlarmReminderScheduler.EXTRA_TITLE) ?: return
        val subtitle = intent.getStringExtra(AlarmReminderScheduler.EXTRA_SUBTITLE)
        val body = intent.getStringExtra(AlarmReminderScheduler.EXTRA_BODY) ?: return

        CalendarReminderChannels.ensure(context)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        // 点按通知回到应用；用启动 Intent，不与整合层导航耦合。
        val contentIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentPendingIntent = contentIntent?.let { launchIntent ->
            PendingIntent.getActivity(
                context,
                eventId.hashCode(),
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_IMMUTABLE
                    } else {
                        0
                    },
            )
        }

        val notification = Notification.Builder(context, CalendarReminderChannels.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(subtitle)
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .build()

        context.getSystemService(android.app.NotificationManager::class.java)
            ?.notify(eventId.hashCode(), notification)
    }
}

/**
 * 开机重排 receiver（manifest 注册）：
 * 重启后 AlarmManager 清空，从 events.json 重建全部待发提醒。
 *
 * BOOT_COMPLETED 为受保护系统广播（仅系统能发送），exported=false 仍可收到，
 * 同时避免第三方应用伪造该广播。
 */
class CalendarBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // init 读取 events.json 后会重排；显式再调一次保证语义集中、幂等（闹钟同 key 覆盖）。
        CalendarEventStore(context).rescheduleAllReminders()
    }
}
