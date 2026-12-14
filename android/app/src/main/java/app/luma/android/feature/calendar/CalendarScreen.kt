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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.luma.android.R
import app.luma.android.core.l10n.L10n
import app.luma.android.core.ui.LumaAddButton
import app.luma.android.core.ui.LumaCard
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import app.luma.android.core.ui.LumaTopAction
import app.luma.android.core.ui.LumaIconTile
import app.luma.android.core.ui.LumaListRow
import app.luma.android.core.ui.LumaPalette
import app.luma.android.core.ui.LumaPill
import app.luma.android.core.ui.LumaSectionHeader
import app.luma.android.core.ui.LumaTextField
import java.util.UUID

/** 周末/调休着色（ColorOS 日历的橙）。 */
private val WeekendColor = Color(0xFFE8873A)

/** 节假日红。 */
private val HolidayColor = Color(0xFFE5484D)

/** 节气绿。 */
private val SolarTermColor = Color(0xFF23B26D)

/** 事件编辑器草稿来源（打开时冻结初值，对话框内部自持可变草稿）。 */
private data class EventEditorState(
    val editingId: UUID?,
    val initialTitle: String,
    val initialHour: Int,
    val initialMinute: Int,
    val initialLead: CalendarReminderLead?,
    val initialRecurrence: CalendarRecurrence? = null,
)

/** 待确认删除的事件：重复事件记录当前选中的发生日期，删除作用于整个系列。 */
private data class PendingDeletion(
    val event: LumaCalendarEvent,
    val occurrenceMillis: Long,
)

/**
 * 日历页：ColorOS 风格月视图 + 选中日摘要卡 + 当日事件分组卡。
 *
 * 视觉结构对齐 OPPO 文件管理：纯平灰底上放白色大圆角卡片，
 * 月卡内部用无底色的日期格，选中日以主色圆点标记，避免整屏小灰块。
 *
 * 文案纪律：静态标签走 strings 资源（calendar_ 前缀），动态拼接文案走 L10n.t。
 */
@Composable
fun CalendarScreen(
    store: CalendarEventStore,
    modifier: Modifier = Modifier,
    onNestedPageChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val events by store.events.collectAsState()
    val nowMillis = remember { System.currentTimeMillis() }
    var displayedMonth by remember { mutableStateOf(CalendarData.startOfMonth(nowMillis)) }
    var selectedDay by remember { mutableStateOf(CalendarData.startOfDay(nowMillis)) }
    var editorState by remember { mutableStateOf<EventEditorState?>(null) }
    var pendingDeletion by remember { mutableStateOf<PendingDeletion?>(null) }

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
    // 选中日的事件列表含重复事件展开（按发生时刻升序）。
    val dayOccurrences = remember(events, selectedDay) { store.occurrencesOn(selectedDay) }
    // 月视图圆点计数同样含重复事件展开，只统计当前可见网格覆盖的日期范围。
    val eventCountsByDay = remember(events, days) {
        if (days.isEmpty()) {
            emptyMap()
        } else {
            store.occurrenceCountsByDay(days.first().date, days.last().date)
        }
    }
    val selectedInfo = remember(selectedDay) {
        CalendarData.monthDays(containing = selectedDay, today = nowMillis)
            .firstOrNull { it.date == selectedDay }
    }

    fun openEditorForSelectedDay() {
        val defaultTime = CalendarData.defaultEventTime(forDay = selectedDay, now = nowMillis)
        editorState = EventEditorState(
            editingId = null,
            initialTitle = "",
            initialHour = hourOf(defaultTime),
            initialMinute = minuteOf(defaultTime),
            initialLead = CalendarReminderLead.FIVE_MINUTES,
            initialRecurrence = null,
        )
    }

    val editing = editorState
    if (editing != null) {
        LaunchedEffect(Unit) { onNestedPageChange(true) }
        BackHandler { editorState = null }
        EventEditorPage(
            state = editing,
            selectedDay = selectedDay,
            nowMillis = nowMillis,
            onSave = { title, hour, minute, lead, recurrence ->
                val dateSeconds = CalendarData.millisToSeconds(
                    CalendarData.date(onDay = selectedDay, hour = hour, minute = minute),
                )
                if (editing.editingId == null) {
                    store.addEvent(
                        title = title,
                        date = dateSeconds,
                        reminderLead = lead,
                        recurrence = recurrence,
                    )
                } else {
                    store.updateEvent(
                        id = editing.editingId,
                        title = title,
                        date = dateSeconds,
                        reminderLead = lead,
                        recurrence = recurrence,
                    )
                }
                if (lead != null) requestPostNotificationsIfNeeded()
                editorState = null
            },
            onDelete = {
                val eventId = editing.editingId
                if (eventId != null) {
                    store.event(eventId)?.let { event ->
                        pendingDeletion = PendingDeletion(
                            event = event,
                            occurrenceMillis = CalendarData.date(
                                onDay = selectedDay,
                                hour = hourOf(event.dateMillis()),
                                minute = minuteOf(event.dateMillis()),
                            ),
                        )
                    }
                }
            },
            onCancel = { editorState = null },
        )
    } else {
        LaunchedEffect(Unit) { onNestedPageChange(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            MonthCard(
                monthTitle = CalendarData.monthTitle(displayedMonth),
                days = days,
                selectedDay = selectedDay,
                eventCountsByDay = eventCountsByDay,
                onPrevious = { displayedMonth = CalendarData.addingMonths(-1, displayedMonth) },
                onNext = { displayedMonth = CalendarData.addingMonths(1, displayedMonth) },
                onToday = {
                    selectedDay = CalendarData.startOfDay(nowMillis)
                    displayedMonth = CalendarData.startOfMonth(nowMillis)
                },
                onSelectDay = { day ->
                    selectedDay = day.date
                    editorState = null
                    if (!day.isInDisplayedMonth) {
                        displayedMonth = CalendarData.startOfMonth(day.date)
                    }
                },
            )
        }

        item {
            DaySummaryStrip(
                day = selectedInfo,
                monthTitle = CalendarData.monthTitle(selectedDay),
            )
        }

        item {
            LumaSectionHeader(
                title = stringResource(R.string.calendar_events_header),
                count = if (dayOccurrences.isNotEmpty()) {
                    L10n.t(zh = "${dayOccurrences.size} 个", en = "${dayOccurrences.size}")
                } else {
                    null
                },
                action = {
                    LumaAddButton(
                        contentDescription = stringResource(R.string.calendar_add_event),
                        onClick = { openEditorForSelectedDay() },
                    )
                },
            )
        }

        if (dayOccurrences.isEmpty()) {
            item { EmptyEventsCard(onAdd = { openEditorForSelectedDay() }) }
        } else {
            item {
                androidx.compose.material3.Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        dayOccurrences.forEachIndexed { index, occurrence ->
                            val event = occurrence.event
                            EventRow(
                                event = event,
                                occurrenceMillis = occurrence.dateMillis,
                                showDivider = index != dayOccurrences.lastIndex,
                                onEdit = {
                                    editorState = EventEditorState(
                                        editingId = event.id,
                                        initialTitle = event.title,
                                        initialHour = hourOf(occurrence.dateMillis),
                                        initialMinute = minuteOf(occurrence.dateMillis),
                                        initialLead = event.reminderLead,
                                        initialRecurrence = event.recurrence,
                                    )
                                },
                                onDelete = {
                                    pendingDeletion = PendingDeletion(
                                        event = event,
                                        occurrenceMillis = occurrence.dateMillis,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    }

    val deletion = pendingDeletion
    if (deletion != null) {
        DeleteConfirmDialog(
            event = deletion.event,
            occurrenceMillis = deletion.occurrenceMillis,
            onConfirm = {
                store.removeEvent(deletion.event.id)
                pendingDeletion = null
                editorState = null
            },
            onDismiss = { pendingDeletion = null },
        )
    }
}

// ---------------------------------------------------------------- 月卡

/** 白色大圆角月卡：月份 + 今天 + 翻页 + 周表头 + 日期网格 + 图例。 */
@Composable
private fun MonthCard(
    monthTitle: String,
    days: List<CalendarDay>,
    selectedDay: Long,
    eventCountsByDay: Map<Long, Int>,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
    onSelectDay: (CalendarDay) -> Unit,
) {
    LumaCard(contentPadding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = monthTitle,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onToday),
            ) {
                Text(
                    text = stringResource(R.string.calendar_today),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            MonthArrowButton(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = stringResource(R.string.calendar_previous_month),
                onClick = onPrevious,
            )
            Spacer(modifier = Modifier.width(4.dp))
            MonthArrowButton(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.calendar_next_month),
                onClick = onNext,
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        WeekdayHeader()
        Spacer(modifier = Modifier.height(2.dp))
        MonthGrid(
            days = days,
            selectedDay = selectedDay,
            eventCountsByDay = eventCountsByDay,
            onSelectDay = onSelectDay,
        )
        Spacer(modifier = Modifier.height(6.dp))
        LegendRow()
    }
}

@Composable
private fun MonthArrowButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.size(30.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(30.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

@Composable
private fun WeekdayHeader() {
    val symbols = CalendarData.weekdaySymbols
    Row(modifier = Modifier.fillMaxWidth()) {
        symbols.forEachIndexed { index, symbol ->
            Text(
                text = symbol,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = if (index >= 5) {
                    WeekendColor
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center,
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
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        days.chunked(7).forEach { week ->
            Row(modifier = Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    DayCell(
                        day = day,
                        isSelected = day.date == selectedDay,
                        eventCount = eventCountsByDay[day.date] ?: 0,
                        onClick = { onSelectDay(day) },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(7 - week.size) { Spacer(modifier = Modifier.weight(1f)) }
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
        isSelected -> Color.White
        !day.isInDisplayedMonth -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
        day.holiday?.kind == CalendarHolidayKind.HOLIDAY || day.festival != null -> HolidayColor
        day.isWeekend -> WeekendColor
        else -> MaterialTheme.colorScheme.onSurface
    }
    val marker = day.marker
    val markerColor = when {
        day.solarTerm != null -> SolarTermColor
        day.holiday?.kind == CalendarHolidayKind.WORKDAY -> WeekendColor
        else -> HolidayColor
    }
    val lunarColor = when {
        !day.isInDisplayedMonth -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClickLabel = dayAccessibilityLabel(day, eventCount)) { onClick() },
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                    )
                    .then(
                        if (day.isToday && !isSelected) {
                            Modifier.border(1.25.dp, LumaPalette.Accent, CircleShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = day.dayNumber.toString(),
                    fontSize = 14.sp,
                    lineHeight = 16.sp,
                    fontWeight = if (isSelected || day.isToday) FontWeight.Bold else FontWeight.Medium,
                    color = when {
                        isSelected -> MaterialTheme.colorScheme.surface
                        day.isToday -> LumaPalette.Accent
                        else -> numberColor
                    },
                )
            }
            Text(
                text = day.lunarText,
                fontSize = 9.sp,
                lineHeight = 11.sp,
                color = lunarColor,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
            if (marker != null) {
                Text(
                    text = marker,
                    fontSize = 8.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = markerColor,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            } else if (eventCount > 0) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(3.5.dp)
                        .clip(CircleShape)
                        .background(LumaPalette.Accent),
                )
            } else {
                Spacer(modifier = Modifier.height(5.dp))
            }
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

@Composable
private fun LegendRow() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            fontSize = 9.sp,
            lineHeight = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------- 选中日摘要

/** 紧凑的当日摘要条：大日期 + 星期/月份 + 农历/节日 + 事件数，替代首版两张高卡片。 */
@Composable
private fun DaySummaryStrip(
    day: CalendarDay?,
    monthTitle: String,
) {
    if (day == null) return
    val fullDate = CalendarData.fullDateText(day.date)
    val weekday = if (fullDate.contains("星期")) {
        fullDate.substringAfterLast(' ')
    } else {
        fullDate.substringBefore(',')
    }
    val annotations = buildList {
        add(stringResource(R.string.calendar_lunar))
        add(day.lunarText)
        day.solarTerm?.let { add(CalendarData.localizedName(it)) }
        day.label?.let { add(it) }
    }.joinToString(" · ")

    LumaCard(contentPadding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = day.dayNumber.toString(),
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = weekday,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = monthTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = annotations,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val tag = if (day.isToday) {
                stringResource(R.string.calendar_legend_today)
            } else {
                day.label
            }
            if (tag != null) {
                Spacer(modifier = Modifier.width(8.dp))
                if (day.isToday) {
                    LumaPill(
                        text = tag,
                        container = LumaPalette.Accent.copy(alpha = 0.12f),
                        contentColor = LumaPalette.Accent,
                    )
                } else {
                    val tagColor = if (day.holiday?.kind == CalendarHolidayKind.WORKDAY) {
                        WeekendColor
                    } else {
                        HolidayColor
                    }
                    LumaPill(
                        text = tag,
                        container = tagColor.copy(alpha = 0.12f),
                        contentColor = tagColor,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 事件列表

@Composable
private fun EmptyEventsCard(onAdd: () -> Unit) {
    LumaCard(
        contentPadding = 12.dp,
        onClick = onAdd,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.calendar_no_events),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.calendar_add_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EventRow(
    event: LumaCalendarEvent,
    occurrenceMillis: Long,
    showDivider: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val reminderText = event.reminderLead?.title ?: stringResource(R.string.calendar_no_reminder)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .clip(RoundedCornerShape(16.dp))
                .clickable(onClick = onEdit)
                .padding(start = 10.dp, end = 0.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LumaIconTile(
                icon = Icons.Filled.Notifications,
                container = LumaPalette.Accent,
                size = 40.dp,
                iconSize = 20.dp,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = buildList {
                        add(CalendarData.timeText(occurrenceMillis))
                        add(reminderText)
                        event.recurrence?.let { add(it.title) }
                    }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.calendar_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 66.dp, end = 14.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

// ---------------------------------------------------------------- 对话框

@Composable
private fun EventEditorPage(
    state: EventEditorState,
    selectedDay: Long,
    nowMillis: Long,
    onSave: (
        title: String,
        hour: Int,
        minute: Int,
        lead: CalendarReminderLead?,
        recurrence: CalendarRecurrence?,
    ) -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    var draftTitle by remember { mutableStateOf(state.initialTitle) }
    var draftLead by remember { mutableStateOf(state.initialLead) }
    var draftRecurrence by remember { mutableStateOf(state.initialRecurrence) }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 18.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LumaTopAction(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.calendar_cancel),
                onClick = onCancel,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(
                        if (state.editingId == null) R.string.calendar_new_event
                        else R.string.calendar_edit_event,
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = CalendarData.fullDateText(selectedDay),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.editingId != null) {
                LumaTopAction(
                    icon = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.calendar_delete),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = onDelete,
                )
            }
            Button(
                onClick = {
                    onSave(
                        draftTitle.trim(),
                        timeState.hour,
                        timeState.minute,
                        draftLead,
                        draftRecurrence,
                    )
                },
                enabled = draftTitle.isNotBlank(),
            ) {
                Text(text = stringResource(R.string.calendar_save))
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LumaCard(contentPadding = 14.dp) {
                Text(
                    text = stringResource(R.string.calendar_event_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(6.dp))
                LumaTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    singleLine = true,
                    placeholder = stringResource(R.string.calendar_event_title_hint),
                )
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = stringResource(R.string.calendar_event_time),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    TimePicker(state = timeState)
                }
                Spacer(modifier = Modifier.height(8.dp))
                ReminderLeadDropdown(
                    selected = draftLead,
                    onSelect = { draftLead = it },
                )
                Spacer(modifier = Modifier.height(10.dp))
                RecurrenceDropdown(
                    selected = draftRecurrence,
                    onSelect = { draftRecurrence = it },
                )
                if (draftRecurrence != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.calendar_recurrence_series_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isReminderOverdue) {
                    Spacer(modifier = Modifier.height(10.dp))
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
        }
    }
}

@Composable
private fun ReminderLeadDropdown(
    selected: CalendarReminderLead?,
    onSelect: (CalendarReminderLead?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.calendar_reminder),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(5.dp))
        Box {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = true },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = selected?.title ?: stringResource(R.string.calendar_no_reminder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            DropdownMenu(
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
}

@Composable
private fun RecurrenceDropdown(
    selected: CalendarRecurrence?,
    onSelect: (CalendarRecurrence?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.calendar_recurrence),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(5.dp))
        Box {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = true },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = selected?.title ?: stringResource(R.string.calendar_recurrence_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(R.string.calendar_recurrence_none)) },
                    onClick = {
                        onSelect(null)
                        expanded = false
                    },
                )
                CalendarRecurrence.entries.forEach { recurrence ->
                    DropdownMenuItem(
                        text = { Text(text = recurrence.title) },
                        onClick = {
                            onSelect(recurrence)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    event: LumaCalendarEvent,
    occurrenceMillis: Long,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = stringResource(R.string.calendar_delete_event_title),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Text(
                text = stringResource(
                    if (event.recurrence != null) {
                        R.string.calendar_delete_event_recurring_message
                    } else {
                        R.string.calendar_delete_event_message
                    },
                    event.title,
                    CalendarData.shortDateTimeText(occurrenceMillis),
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(R.string.calendar_delete),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.calendar_cancel))
            }
        },
    )
}

// ---------------------------------------------------------------- 工具

private fun hourOf(millis: Long): Int = CalendarData.hourMinute(millis).first

private fun minuteOf(millis: Long): Int = CalendarData.hourMinute(millis).second
