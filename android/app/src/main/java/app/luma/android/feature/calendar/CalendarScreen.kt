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
    } else {
        LaunchedEffect(Unit) { onNestedPageChange(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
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
            DaySummaryCards(
                day = selectedInfo,
                monthTitle = CalendarData.monthTitle(selectedDay),
                eventCount = dayEvents.size,
                onAdd = { openEditorForSelectedDay() },
            )
        }

        item {
            EventsHeader(
                eventCount = dayEvents.size,
                onAdd = { openEditorForSelectedDay() },
            )
        }

        if (dayEvents.isEmpty()) {
            item { EmptyEventsCard(onAdd = { openEditorForSelectedDay() }) }
        } else {
            item {
                androidx.compose.material3.Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        dayEvents.forEachIndexed { index, event ->
                            EventRow(
                                event = event,
                                showDivider = index != dayEvents.lastIndex,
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
        }
    }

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
    LumaCard(contentPadding = 16.dp) {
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
                modifier = Modifier.clickable(onClick = onToday),
            ) {
                Text(
                    text = stringResource(R.string.calendar_today),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            MonthArrowButton(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = stringResource(R.string.calendar_previous_month),
                onClick = onPrevious,
            )
            Spacer(modifier = Modifier.width(6.dp))
            MonthArrowButton(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.calendar_next_month),
                onClick = onNext,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        WeekdayHeader()
        Spacer(modifier = Modifier.height(2.dp))
        MonthGrid(
            days = days,
            selectedDay = selectedDay,
            eventCountsByDay = eventCountsByDay,
            onSelectDay = onSelectDay,
        )
        Spacer(modifier = Modifier.height(10.dp))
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
        modifier = Modifier.size(34.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(34.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(19.dp),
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
            .height(54.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = dayAccessibilityLabel(day, eventCount)) { onClick() },
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                    )
                    .then(
                        if (day.isToday && !isSelected) {
                            Modifier.border(1.5.dp, LumaPalette.Accent, CircleShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = day.dayNumber.toString(),
                    fontSize = 15.sp,
                    lineHeight = 18.sp,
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
                fontSize = 9.5.sp,
                lineHeight = 12.sp,
                color = lunarColor,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
            if (marker != null) {
                Text(
                    text = marker,
                    fontSize = 8.5.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = markerColor,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            } else if (eventCount > 0) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(LumaPalette.Accent),
                )
            } else {
                Spacer(modifier = Modifier.height(6.dp))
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
        horizontalArrangement = Arrangement.spacedBy(10.dp),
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
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            fontSize = 9.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------- 选中日摘要

/** 两张并排的白色统计卡：左「选中日期」、右「事件数」。 */
@Composable
private fun DaySummaryCards(
    day: CalendarDay?,
    monthTitle: String,
    eventCount: Int,
    onAdd: () -> Unit,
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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(150.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LumaCard(
            modifier = Modifier
                .weight(1.55f)
                .fillMaxHeight(),
            contentPadding = 18.dp,
        ) {
            Text(
                text = stringResource(R.string.calendar_date_details),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = day.dayNumber.toString(),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Column {
                    Text(
                        text = weekday,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = monthTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = annotations,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        LumaCard(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(onClick = onAdd),
            contentPadding = 18.dp,
        ) {
            Text(
                text = stringResource(R.string.calendar_events_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = eventCount.toString(),
                    style = MaterialTheme.typography.displaySmall,
                    color = if (eventCount > 0) {
                        LumaPalette.Accent
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                    },
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.calendar_events_unit),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 7.dp),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    tint = LumaPalette.Accent,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = stringResource(R.string.calendar_add_event),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = LumaPalette.Accent,
                    maxLines = 1,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 事件列表

@Composable
private fun EventsHeader(eventCount: Int, onAdd: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.calendar_events_header),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (eventCount > 0) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = L10n.t(
                    zh = "$eventCount 个",
                    en = "$eventCount",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Surface(
            modifier = Modifier.size(34.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
        ) {
            IconButton(onClick = onAdd, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.calendar_add_event),
                    tint = Color.White,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
private fun EmptyEventsCard(onAdd: () -> Unit) {
    LumaCard(
        modifier = Modifier.clickable(onClick = onAdd),
        contentPadding = 18.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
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
    showDivider: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onEdit)
                .padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LumaIconTile(
                icon = Icons.Filled.Notifications,
                container = LumaPalette.Accent,
                size = 44.dp,
                iconSize = 21.dp,
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = CalendarData.timeText(event.dateMillis()) + " · " +
                        (event.reminderLead?.title ?: stringResource(R.string.calendar_no_reminder)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.calendar_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 76.dp, end = 18.dp)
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                    onSave(draftTitle.trim(), timeState.hour, timeState.minute, draftLead)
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
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LumaCard(contentPadding = 18.dp) {
                Text(
                    text = stringResource(R.string.calendar_event_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                LumaTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    singleLine = true,
                    placeholder = stringResource(R.string.calendar_event_title_hint),
                )
                Spacer(modifier = Modifier.height(18.dp))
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
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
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
private fun DeleteConfirmDialog(
    event: LumaCalendarEvent,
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
                    R.string.calendar_delete_event_message,
                    event.title,
                    CalendarData.shortDateTimeText(event.dateMillis()),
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
