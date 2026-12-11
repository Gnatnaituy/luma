@file:OptIn(ExperimentalMaterial3Api::class)

package app.luma.android.feature.calendar

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.luma.android.R
import app.luma.android.core.l10n.L10n
import app.luma.android.core.ui.LumaPalette
import java.util.UUID

/** 周末/调休着色（浅深色主题下均可见的中明度）。 */
private val WeekendColor = Color(0xFFE08A2E)
private val HolidayColor = Color(0xFFD8433B)
private val SolarTermColor = Color(0xFF2E9E5B)

/** 事件编辑器草稿来源（打开时冻结初值，对话框内部自持可变草稿）。 */
private data class EventEditorState(
    val editingId: UUID?,
    val initialTitle: String,
    val initialHour: Int,
    val initialMinute: Int,
    val initialLead: CalendarReminderLead?,
)

/**
 * 日历页：月视图网格（周一开头，与 Mac CalendarService 一致）+ 当日事件列表 + 事件增删改。
 *
 * 文案纪律：静态标签走 strings 资源（calendar_ 前缀），动态拼接文案走 L10n.t。
 */
@Composable
fun CalendarScreen(
    store: CalendarEventStore,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val events by store.events.collectAsState()
    val nowMillis = remember { System.currentTimeMillis() }
    var displayedMonth by remember { mutableStateOf(CalendarData.startOfMonth(nowMillis)) }
    var selectedDay by remember { mutableStateOf(CalendarData.startOfDay(nowMillis)) }
    var editorState by remember { mutableStateOf<EventEditorState?>(null) }
    var pendingDeletion by remember { mutableStateOf<LumaCalendarEvent?>(null) }

    // 首次保存带提醒的事件时请求通知权限；已拒绝/已授予则不再弹（无请求循环）。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    fun requestPostNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context is android.app.Activity &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val days = remember(displayedMonth) {
        CalendarData.monthDays(containing = displayedMonth, today = nowMillis)
    }
    val dayEvents = remember(events, selectedDay) { store.eventsOn(selectedDay) }
    val eventCountsByDay = remember(events) {
        events.groupingBy { CalendarData.startOfDay(it.dateMillis()) }.eachCount()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp),
    ) {
        item {
            CalendarToolbar(
                monthTitle = CalendarData.monthTitle(displayedMonth),
                onPrevious = { displayedMonth = CalendarData.addingMonths(-1, displayedMonth) },
                onNext = { displayedMonth = CalendarData.addingMonths(1, displayedMonth) },
                onToday = {
                    selectedDay = CalendarData.startOfDay(nowMillis)
                    displayedMonth = CalendarData.startOfMonth(nowMillis)
                },
            )
        }
        item { WeekdayHeader() }
        item {
            MonthGrid(
                days = days,
                selectedDay = selectedDay,
                eventCountsByDay = eventCountsByDay,
                onSelectDay = { day ->
                    selectedDay = day.date
                    editorState = null
                    if (!day.isInDisplayedMonth) {
                        displayedMonth = CalendarData.startOfMonth(day.date)
                    }
                },
            )
        }
        item { LegendRow() }
        item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
        item { DaySummary(selectedDay = selectedDay) }
        item {
            EventsHeader(
                dayEvents = dayEvents,
                onAdd = {
                    val defaultTime = CalendarData.defaultEventTime(forDay = selectedDay, now = nowMillis)
                    editorState = EventEditorState(
                        editingId = null,
                        initialTitle = "",
                        initialHour = hourOf(defaultTime),
                        initialMinute = minuteOf(defaultTime),
                        initialLead = CalendarReminderLead.FIVE_MINUTES,
                    )
                },
            )
        }
        if (dayEvents.isEmpty()) {
            item {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                ) {
                    Text(
                        text = stringResource(R.string.calendar_no_events),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(dayEvents, key = { it.id }) { event ->
                Box(modifier = Modifier.animateItem()) {
                    EventRow(
                        event = event,
                        onEdit = {
                            editorState = EventEditorState(
                                editingId = event.id,
                                initialTitle = event.title,
                                initialHour = hourOf(event.dateMillis()),
                                initialMinute = minuteOf(event.dateMillis()),
                                initialLead = event.reminderLead,
                            )
                        },
                        onDelete = { pendingDeletion = event },
                    )
                }
            }
        }
    }

    val editing = editorState
    if (editing != null && pendingDeletion == null) {
        EventEditorDialog(
            state = editing,
            selectedDay = selectedDay,
            nowMillis = nowMillis,
            onSave = { title, hour, minute, lead ->
                val dateSeconds = CalendarData.millisToSeconds(
                    CalendarData.date(onDay = selectedDay, hour = hour, minute = minute),
                )
                if (editing.editingId == null) {
                    store.addEvent(title = title, date = dateSeconds, reminderLead = lead)
                } else {
                    store.updateEvent(
                        id = editing.editingId,
                        title = title,
                        date = dateSeconds,
                        reminderLead = lead,
                    )
                }
                if (lead != null) requestPostNotificationsIfNeeded()
                editorState = null
            },
            onDelete = {
                val eventId = editing.editingId
                if (eventId != null) store.event(eventId)?.let { pendingDeletion = it }
            },
            onCancel = { editorState = null },
        )
    }

    val deletion = pendingDeletion
    if (deletion != null) {
        DeleteConfirmDialog(
            event = deletion,
            onConfirm = {
                store.removeEvent(deletion.id)
                pendingDeletion = null
                editorState = null
            },
            onDismiss = { pendingDeletion = null },
        )
    }
}

// ---- 顶部工具栏 ----

@Composable
private fun CalendarToolbar(
    monthTitle: String,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = monthTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }
        OutlinedButton(onClick = onToday) {
            Text(text = stringResource(R.string.calendar_today))
        }
        IconButton(onClick = onPrevious) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = stringResource(R.string.calendar_previous_month),
            )
        }
        IconButton(onClick = onNext) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.calendar_next_month),
            )
        }
    }
}

// ---- 月视图网格 ----

@Composable
private fun WeekdayHeader() {
    val symbols = CalendarData.weekdaySymbols
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        symbols.forEachIndexed { index, symbol ->
            Text(
                text = symbol,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (index >= 5) WeekendColor else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MonthGrid(
    days: List<CalendarDay>,
    selectedDay: Long,
    eventCountsByDay: Map<Long, Int>,
    onSelectDay: (CalendarDay) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
        days.chunked(7).forEach { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                week.forEach { day ->
                    DayCell(
                        day = day,
                        isSelected = day.date == selectedDay,
                        eventCount = eventCountsByDay[day.date] ?: 0,
                        onClick = { onSelectDay(day) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    day: CalendarDay,
    isSelected: Boolean,
    eventCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val numberColor = when {
        !day.isInDisplayedMonth -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
        day.holiday?.kind == CalendarHolidayKind.HOLIDAY || day.festival != null -> HolidayColor
        day.isWeekend -> WeekendColor
        else -> MaterialTheme.colorScheme.onSurface
    }
    val markerColor = when {
        day.solarTerm != null -> SolarTermColor
        day.holiday?.kind == CalendarHolidayKind.WORKDAY -> WeekendColor
        else -> HolidayColor
    }
    val cellBackground = if (isSelected) {
        LumaPalette.Accent.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.onSurface.copy(
            alpha = if (day.isInDisplayedMonth) 0.04f else 0.02f,
        )
    }

    Box(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(cellBackground)
            .then(
                if (day.isToday) {
                    Modifier.border(
                        width = 1.dp,
                        color = LumaPalette.Accent.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(10.dp),
                    )
                } else {
                    Modifier
                },
            )
            .clickable(onClickLabel = dayAccessibilityLabel(day, eventCount)) { onClick() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = day.dayNumber.toString(),
                    fontSize = 16.sp,
                    fontWeight = if (day.isToday) FontWeight.Bold else FontWeight.Medium,
                    color = numberColor,
                )
                Spacer(modifier = Modifier.weight(1f))
                if (eventCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(LumaPalette.Accent)
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = eventCount.toString(),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                } else if (day.isToday) {
                    Box(
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(LumaPalette.Accent),
                    )
                }
            }
            Text(
                text = day.lunarText,
                fontSize = 10.sp,
                color = if (day.isInDisplayedMonth) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
            Text(
                text = day.marker ?: " ",
                fontSize = 9.sp,
                fontWeight = FontWeight.Medium,
                color = markerColor,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

private fun dayAccessibilityLabel(day: CalendarDay, eventCount: Int): String {
    val values = buildList {
        add(L10n.t(zh = "${day.dayNumber}日", en = "Day ${day.dayNumber}"))
        add(day.lunarText)
        day.label?.let { add(it) }
        if (eventCount > 0) {
            add(L10n.t(zh = "$eventCount 个事件", en = "$eventCount events"))
        }
        if (day.isToday) add(L10n.t(zh = "今天", en = "Today"))
    }
    return values.joinToString(L10n.t(zh = "，", en = ", "))
}

// ---- 图例 ----

@Composable
private fun LegendRow() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.padding(top = 6.dp),
    ) {
        LegendDot(color = LumaPalette.Accent, label = stringResource(R.string.calendar_legend_today))
        LegendDot(color = LumaPalette.Accent, label = stringResource(R.string.calendar_legend_event))
        LegendDot(color = SolarTermColor, label = stringResource(R.string.calendar_legend_solar_term))
        LegendDot(color = HolidayColor, label = stringResource(R.string.calendar_legend_holiday))
        LegendDot(color = WeekendColor, label = stringResource(R.string.calendar_legend_workday))
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(modifier = Modifier.size(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---- 选中日摘要 + 当日事件 ----

@Composable
private fun DaySummary(selectedDay: Long) {
    val day = remember(selectedDay) {
        CalendarData.monthDays(containing = selectedDay, today = selectedDay)
            .firstOrNull { it.date == selectedDay }
    } ?: return

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = day.dayNumber.toString(),
            fontSize = 34.sp,
            fontWeight = FontWeight.Bold,
            color = if (day.isWeekend) WeekendColor else MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.size(10.dp))
        Column {
            Text(
                text = CalendarData.fullDateText(day.date),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            val annotations = buildList {
                add(stringResource(R.string.calendar_lunar))
                add(day.lunarText)
                day.solarTerm?.let { add(CalendarData.localizedName(it)) }
                day.label?.let { add(it) }
            }
            Text(
                text = annotations.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EventsHeader(
    dayEvents: List<LumaCalendarEvent>,
    onAdd: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 6.dp),
    ) {
        Text(
            text = stringResource(R.string.calendar_events_header),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (dayEvents.isNotEmpty()) {
            Spacer(modifier = Modifier.size(6.dp))
            Text(
                text = L10n.t(
                    zh = "${dayEvents.size} 个事件",
                    en = "${dayEvents.size} ${if (dayEvents.size == 1) "event" else "events"}",
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = onAdd) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.size(4.dp))
            Text(text = stringResource(R.string.calendar_add_event))
        }
    }
}

@Composable
private fun EventRow(
    event: LumaCalendarEvent,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
            .clickable { onEdit() }
            .padding(start = 10.dp, top = 4.dp, bottom = 4.dp, end = 0.dp),
    ) {
        Text(
            text = CalendarData.timeText(event.dateMillis()),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = LumaPalette.Accent,
        )
        Spacer(modifier = Modifier.size(8.dp))
        Text(
            text = event.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = event.reminderLead?.title ?: stringResource(R.string.calendar_no_reminder),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.calendar_delete),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// ---- 对话框 ----

@Composable
private fun EventEditorDialog(
    state: EventEditorState,
    selectedDay: Long,
    nowMillis: Long,
    onSave: (title: String, hour: Int, minute: Int, lead: CalendarReminderLead?) -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    var draftTitle by remember { mutableStateOf(state.initialTitle) }
    var draftLead by remember { mutableStateOf(state.initialLead) }
    val context = LocalContext.current
    val timeState = rememberTimePickerState(
        initialHour = state.initialHour,
        initialMinute = state.initialMinute,
        is24Hour = android.text.format.DateFormat.is24HourFormat(context),
    )

    val eventMillis = CalendarData.date(
        onDay = selectedDay,
        hour = timeState.hour,
        minute = timeState.minute,
    )
    val fireMillis = draftLead?.let { eventMillis - it.minutes * 60_000L }
    val isReminderOverdue = fireMillis != null && fireMillis <= nowMillis

    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                text = stringResource(
                    if (state.editingId == null) R.string.calendar_new_event
                    else R.string.calendar_edit_event,
                ),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    singleLine = true,
                    label = { Text(text = stringResource(R.string.calendar_event_title_hint)) },
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.calendar_event_time),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TimePicker(state = timeState)
                Spacer(modifier = Modifier.height(12.dp))
                ReminderLeadDropdown(
                    selected = draftLead,
                    onSelect = { draftLead = it },
                )
                if (isReminderOverdue) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = null,
                            tint = WeekendColor,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            text = stringResource(R.string.calendar_reminder_overdue),
                            style = MaterialTheme.typography.labelSmall,
                            color = WeekendColor,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(draftTitle.trim(), timeState.hour, timeState.minute, draftLead)
                },
                enabled = draftTitle.isNotBlank(),
            ) {
                Text(text = stringResource(R.string.calendar_save))
            }
        },
        dismissButton = {
            Row {
                if (state.editingId != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.calendar_delete),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                TextButton(onClick = onCancel) {
                    Text(text = stringResource(R.string.calendar_cancel))
                }
            }
        },
    )
}

@Composable
private fun ReminderLeadDropdown(
    selected: CalendarReminderLead?,
    onSelect: (CalendarReminderLead?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        OutlinedTextField(
            value = selected?.title ?: stringResource(R.string.calendar_no_reminder),
            onValueChange = {},
            readOnly = true,
            label = { Text(text = stringResource(R.string.calendar_reminder)) },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(text = stringResource(R.string.calendar_no_reminder)) },
                onClick = {
                    onSelect(null)
                    expanded = false
                },
            )
            CalendarReminderLead.entries.forEach { lead ->
                DropdownMenuItem(
                    text = { Text(text = lead.title) },
                    onClick = {
                        onSelect(lead)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    event: LumaCalendarEvent,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.calendar_delete_event_title)) },
        text = {
            Text(
                text = stringResource(
                    R.string.calendar_delete_event_message,
                    event.title,
                    CalendarData.shortDateTimeText(event.dateMillis()),
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(R.string.calendar_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.calendar_cancel))
            }
        },
    )
}

// ---- 工具 ----

private fun hourOf(millis: Long): Int = CalendarData.hourMinute(millis).first

private fun minuteOf(millis: Long): Int = CalendarData.hourMinute(millis).second
