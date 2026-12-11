# AndroidManifest 增补条目（日历模块）

骨架方（整合代理）把下列条目合并进 `android/app/src/main/AndroidManifest.xml`。
日历模块自身不修改该文件。

## 1. uses-permission

```xml
<!-- 开机后重排全部事件提醒（CalendarBootReceiver） -->
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<!-- Android 12+ 精确闹钟；未授权时代码自动降级 setAndAllowWhileIdle，不发起请求循环 -->
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />

<!-- Android 13+ 通知展示（事件到期提醒） -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
```

## 2. receiver（application 内注册）

```xml
<!-- 事件到期提醒投递（AlarmManager PendingIntent 唤起；App 未运行也能收） -->
<receiver
    android:name=".feature.calendar.ReminderReceiver"
    android:exported="false" />

<!-- 开机重排全部提醒：AlarmManager 重启后清空，需从 events.json 重建闹钟 -->
<receiver
    android:name=".feature.calendar.CalendarBootReceiver"
    android:exported="false">
    <intent-filter>
        <action android:name="android.intent.action.BOOT_COMPLETED" />
    </intent-filter>
</receiver>
```

说明：

- `ReminderReceiver` 只接收应用自身创建的 PendingIntent 广播，`exported="false"`。
- `CalendarBootReceiver` 的 `BOOT_COMPLETED` 是受保护系统广播（仅系统能发送），
  系统投递不因 `exported="false"` 受阻，同时避免第三方伪造该广播。
  若在部分 OEM 上发现未收到，可改为 `android:exported="true"`（该广播受保护，无实际风险）。
- `SCHEDULE_EXACT_ALARM` 与 `USE_EXACT_ALARM` 二选一即可；此处按模块实现选择前者
  （运行时检查 `canScheduleExactAlarms()`，未授权降级为非精确闹钟）。
- `POST_NOTIFICATIONS` 为运行时权限：`CalendarScreen` 在首次保存带提醒的事件时
  自行发起请求（`rememberLauncherForActivityResult`），无需整合层额外接线；
  若用户拒绝，闹钟照常触发、通知静默不展示。

## 3. 无需改动的其它部分

- 通知渠道 `calendar_reminders` 由 `CalendarReminderChannels.ensure()` 在排期/投递时幂等创建；
- 通知小图标使用框架资源 `android.R.drawable.ic_lock_idle_alarm`，不新增 drawable 资源。
