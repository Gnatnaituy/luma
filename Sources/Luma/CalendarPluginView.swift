import AppKit
import SwiftUI

private enum LumaCalendarViewMode: String, CaseIterable {
    case month
    case year

    var title: String {
        switch self {
        case .month: L10n.text("月", "Month")
        case .year: L10n.text("年", "Year")
        }
    }
}

private enum LumaCalendarEventEditor: Equatable {
    case create
    case edit(UUID)
}

struct CalendarPluginView: View {
    @ObservedObject var store: CalendarEventStore

    @State private var displayedMonth = LumaCalendarData.startOfMonth(Date())
    @State private var selectedDate = LumaCalendarData.startOfDay(Date())
    @State private var viewMode: LumaCalendarViewMode = .month
    @State private var editorMode: LumaCalendarEventEditor?
    @State private var draftTitle = ""
    @State private var draftTime = Date()
    @State private var draftReminder: CalendarReminderLead? = .fiveMinutes

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 5), count: 7)
    private let yearColumns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    private var days: [LumaCalendarDay] {
        LumaCalendarData.monthDays(containing: displayedMonth)
    }

    private var selectedDay: LumaCalendarDay {
        if let day = days.first(where: { $0.date == selectedDate }) { return day }
        let fallbackDate = LumaCalendarData.startOfDay(selectedDate)
        return LumaCalendarData.monthDays(containing: fallbackDate).first(where: { $0.date == fallbackDate })
            ?? days.first!
    }

    /// 当月格子里每天的事件数量，供小圆点标记与无障碍标签复用。
    private var eventCountsByDay: [Date: Int] {
        var counts: [Date: Int] = [:]
        for event in store.events {
            counts[LumaCalendarData.startOfDay(event.date), default: 0] += 1
        }
        return counts
    }

    private var eventDays: Set<Date> {
        Set(eventCountsByDay.keys)
    }

    private var dayEvents: [LumaCalendarEvent] {
        store.events(on: selectedDate)
    }

    var body: some View {
        VStack(spacing: 0) {
            toolbar
            Divider()

            HStack(alignment: .top, spacing: 0) {
                ZStack {
                    if viewMode == .month {
                        calendarGrid
                            .transition(LumaMotion.contentTransition)
                    } else {
                        yearGrid
                            .transition(LumaMotion.contentTransition)
                    }
                }
                    .id(viewMode.rawValue)
                    .frame(maxWidth: .infinity)
                    .animation(LumaMotion.standard, value: viewMode)

                Divider()
                    .padding(.vertical, 4)

                selectedDaySummary
                    .frame(width: 228)
            }
            .padding(16)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .onAppear {
            let today = LumaCalendarData.startOfDay(Date())
            selectedDate = today
            displayedMonth = LumaCalendarData.startOfMonth(today)
            store.refreshNotificationStatus()
            applyFocusRequestIfNeeded()
        }
        .onChange(of: selectedDate) { _, _ in
            if editorMode != nil { closeEditor() }
        }
        .onChange(of: store.focusRequest) { _, _ in
            applyFocusRequestIfNeeded()
        }
    }

    private var toolbar: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(viewMode == .month
                    ? LumaCalendarData.monthTitle(for: displayedMonth)
                    : LumaCalendarData.yearTitle(for: displayedMonth))
                    .font(.title2.weight(.bold))
                Text(L10n.text(
                    "公历 · 农历 · 节气 · 节假日 · 事件提醒",
                    "Solar · Lunar · Solar Terms · Holidays · Reminders"
                ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Spacer()

            Picker("", selection: $viewMode) {
                ForEach(LumaCalendarViewMode.allCases, id: \.self) { mode in
                    Text(mode.title).tag(mode)
                }
            }
            .pickerStyle(.segmented)
            .frame(width: 86)
            .help(L10n.text("切换月视图或年视图", "Switch between month and year views"))

            Button {
                let today = LumaCalendarData.startOfDay(Date())
                displayedMonth = LumaCalendarData.startOfMonth(today)
                selectedDate = today
            } label: {
                Text(L10n.text("今天", "Today"))
            }
            .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 30))

            Button {
                displayedMonth = viewMode == .month
                    ? LumaCalendarData.addingMonths(-1, to: displayedMonth)
                    : LumaCalendarData.addingYears(-1, to: displayedMonth)
            } label: {
                Image(systemName: "chevron.left")
            }
            .buttonStyle(LumaIconButtonStyle(size: 30))
            .help(viewMode == .month
                ? L10n.text("上个月", "Previous Month")
                : L10n.text("上一年", "Previous Year"))

            Button {
                displayedMonth = viewMode == .month
                    ? LumaCalendarData.addingMonths(1, to: displayedMonth)
                    : LumaCalendarData.addingYears(1, to: displayedMonth)
            } label: {
                Image(systemName: "chevron.right")
            }
            .buttonStyle(LumaIconButtonStyle(size: 30))
            .help(viewMode == .month
                ? L10n.text("下个月", "Next Month")
                : L10n.text("下一年", "Next Year"))
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 12)
        .animation(LumaMotion.quick, value: viewMode)
        .animation(LumaMotion.standard, value: displayedMonth)
    }

    private var calendarGrid: some View {
        VStack(spacing: 8) {
            LazyVGrid(columns: columns, spacing: 5) {
                ForEach(Array(LumaCalendarData.weekdaySymbols.enumerated()), id: \.offset) { index, weekday in
                    Text(weekday)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(index >= 5 ? .orange : .secondary)
                        .frame(maxWidth: .infinity, minHeight: 20)
                }
            }

            LazyVGrid(columns: columns, spacing: 5) {
                ForEach(days) { day in
                    LumaCalendarDayCell(
                        day: day,
                        isSelected: day.date == selectedDate,
                        eventCount: eventCountsByDay[day.date] ?? 0
                    ) {
                        selectedDate = day.date
                        if !day.isInDisplayedMonth {
                            displayedMonth = LumaCalendarData.startOfMonth(day.date)
                        }
                    }
                }
            }

            HStack(spacing: 14) {
                legend(color: .accentColor, title: L10n.text("今天", "Today"))
                legend(color: .blue, title: L10n.text("事件", "Event"))
                legend(color: .green, title: L10n.text("节气", "Solar Term"))
                legend(color: .red, title: L10n.text("节假日", "Holiday"))
                legend(color: .orange, title: L10n.text("调休上班", "Make-up Workday"))
                Spacer()
            }
            .font(.caption2)
            .foregroundStyle(.secondary)
            .padding(.top, 4)
        }
    }

    private var yearGrid: some View {
        ScrollView {
            LazyVGrid(columns: yearColumns, spacing: 10) {
                ForEach(1...12, id: \.self) { month in
                    if let monthDate = LumaCalendarData.date(
                        year: Calendar.current.component(.year, from: displayedMonth),
                        month: month
                    ) {
                        LumaCalendarYearMonthCard(
                            monthDate: monthDate,
                            selectedDate: selectedDate,
                            today: LumaCalendarData.startOfDay(Date()),
                            eventDays: eventDays
                        ) { date in
                            selectedDate = date
                        }
                    }
                }
            }
            .padding(.trailing, 4)
        }
    }

    private func legend(color: Color, title: String) -> some View {
        HStack(spacing: 4) {
            Circle()
                .fill(color)
                .frame(width: 6, height: 6)
            Text(title)
        }
    }

    // MARK: - 日期详情

    private var selectedDaySummary: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 6) {
                Text(L10n.text("日期详情", "Date Details"))
                    .font(.headline)
                Spacer(minLength: 0)
                if editorMode == nil {
                    Button(action: beginCreating) {
                        Image(systemName: "plus")
                    }
                    .buttonStyle(LumaIconButtonStyle(size: 24))
                    .help(L10n.text("添加事件提醒", "Add Event Reminder"))
                    .accessibilityLabel(L10n.text("添加事件提醒", "Add Event Reminder"))
                }
            }

            VStack(alignment: .leading, spacing: 3) {
                Text("\(selectedDay.dayNumber)")
                    .font(.system(size: 38, weight: .bold, design: .rounded))
                    .foregroundStyle(selectedDay.isWeekend ? .orange : .primary)
                Text(LumaCalendarData.fullDateText(for: selectedDay.date))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Divider()

            if let editorMode {
                eventEditor(mode: editorMode)
            } else {
                eventSection
                Divider()
                dayAnnotationRows
            }

            Spacer(minLength: 4)
        }
        .padding(.leading, 18)
        .padding(.top, 2)
        .animation(LumaMotion.quick, value: selectedDate)
        .animation(LumaMotion.quick, value: editorMode)
    }

    private var eventSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 5) {
                Image(systemName: "bell.badge")
                    .font(.system(size: 10, weight: .semibold))
                Text(L10n.text("事件提醒", "Reminders"))
                    .font(.caption.weight(.semibold))
                Spacer(minLength: 0)
                if !dayEvents.isEmpty {
                    Text("\(dayEvents.count)")
                        .font(.caption2.weight(.semibold))
                }
            }
            .foregroundStyle(.secondary)

            if dayEvents.isEmpty {
                Text(L10n.text("当天还没有事件", "No events for this day"))
                    .font(.caption)
                    .foregroundStyle(.tertiary)
            } else {
                ScrollView {
                    LazyVStack(spacing: 4) {
                        ForEach(dayEvents) { event in
                            LumaCalendarEventRow(
                                event: event,
                                onEdit: { beginEditing(event) },
                                onDelete: { store.removeEvent(id: event.id) }
                            )
                        }
                    }
                }
                .frame(maxHeight: 150)
            }

            Button { beginCreating() } label: {
                Label(L10n.text("添加事件", "Add Event"), systemImage: "plus")
            }
            .buttonStyle(LumaTextButtonStyle(height: 26))
            .frame(maxWidth: .infinity)

            notificationHint
        }
        .animation(LumaMotion.quick, value: dayEvents.map(\.id))
    }

    @ViewBuilder
    private var notificationHint: some View {
        if store.hasReminderEvents {
            switch store.notificationStatus {
            case .denied:
                VStack(alignment: .leading, spacing: 6) {
                    Text(L10n.text(
                        "系统通知已关闭，提醒不会送达",
                        "Notifications are off, so reminders will not appear"
                    ))
                        .font(.caption2)
                        .foregroundStyle(.orange)
                        .fixedSize(horizontal: false, vertical: true)
                    Button(L10n.text("打开通知设置", "Open Notification Settings")) {
                        CalendarNotificationSettings.open()
                    }
                    .buttonStyle(LumaTextButtonStyle(height: 24))
                }
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(
                    Color.orange.opacity(0.08),
                    in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                )
            case .notDetermined:
                Button(L10n.text("开启通知以接收提醒", "Enable Notifications")) {
                    store.requestNotificationAuthorizationIfNeeded()
                }
                .buttonStyle(LumaTextButtonStyle(height: 26))
                .frame(maxWidth: .infinity)
            case .unknown, .authorized:
                EmptyView()
            }
        }
    }

    private var dayAnnotationRows: some View {
        Group {
            detailRow(
                icon: "moon.stars.fill",
                title: L10n.text("农历", "Lunar"),
                value: selectedDay.lunarText,
                color: .indigo
            )

            if let solarTerm = selectedDay.solarTerm {
                detailRow(
                    icon: "sun.max.fill",
                    title: L10n.text("节气", "Solar Term"),
                    value: LumaCalendarData.localizedName(solarTerm),
                    color: .green
                )
            }

            if let label = selectedDay.label {
                detailRow(
                    icon: selectedDay.holiday?.kind == .workday ? "briefcase.fill" : "flag.fill",
                    title: selectedDay.holiday?.kind == .workday
                        ? L10n.text("工作安排", "Work Schedule")
                        : L10n.text("节日", "Festival"),
                    value: selectedDay.holiday?.kind == .workday
                        ? LumaCalendarData.localizedName(selectedDay.holiday?.name ?? label)
                        : label,
                    color: selectedDay.holiday?.kind == .workday ? .orange : .red
                )
            } else {
                detailRow(
                    icon: "calendar",
                    title: L10n.text("节假日", "Holiday"),
                    value: L10n.text("无特别标记", "No special designation"),
                    color: .secondary
                )
            }
        }
    }

    private func detailRow(icon: String, title: String, value: String, color: Color) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: icon)
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(color)
                .frame(width: 18)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                Text(value)
                    .font(.callout.weight(.semibold))
                    .lineLimit(2)
            }
        }
    }

    // MARK: - 新建与编辑

    private func eventEditor(mode: LumaCalendarEventEditor) -> some View {
        LumaCalendarEventEditorForm(
            isCreating: mode == .create,
            title: $draftTitle,
            time: $draftTime,
            reminder: $draftReminder,
            eventDate: draftEventDate,
            onDelete: deleteAction(for: mode),
            onCancel: closeEditor,
            onSave: saveDraft
        )
    }

    private func deleteAction(for mode: LumaCalendarEventEditor) -> (() -> Void)? {
        guard case .edit(let id) = mode else { return nil }
        return {
            store.removeEvent(id: id)
            closeEditor()
        }
    }

    private var draftEventDate: Date {
        LumaCalendarData.combining(day: selectedDate, time: draftTime)
    }

    private func beginCreating() {
        draftTitle = ""
        draftTime = LumaCalendarData.defaultEventTime(for: selectedDate)
        draftReminder = .fiveMinutes
        editorMode = .create
    }

    private func beginEditing(_ event: LumaCalendarEvent) {
        draftTitle = event.title
        draftTime = event.date
        draftReminder = event.reminderLead
        editorMode = .edit(event.id)
    }

    private func saveDraft() {
        let title = draftTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty, let editorMode else { return }
        let date = draftEventDate
        switch editorMode {
        case .create:
            store.addEvent(title: title, date: date, reminderLead: draftReminder)
        case .edit(let id):
            store.updateEvent(id: id, title: title, date: date, reminderLead: draftReminder)
        }
        closeEditor()
    }

    private func closeEditor() {
        editorMode = nil
    }

    // MARK: - 通知定位

    private func applyFocusRequestIfNeeded() {
        guard let request = store.consumeFocusRequest() else { return }
        let day = LumaCalendarData.startOfDay(request.date)
        selectedDate = day
        displayedMonth = LumaCalendarData.startOfMonth(day)
        viewMode = .month
    }
}

struct LumaCalendarEventEditorForm: View {
    let isCreating: Bool
    @Binding var title: String
    @Binding var time: Date
    @Binding var reminder: CalendarReminderLead?
    /// 保存后事件的实际日期，用来判断提醒时间是否已经过去。
    let eventDate: Date
    /// 编辑已有事件时才提供删除入口。
    let onDelete: (() -> Void)?
    let onCancel: () -> Void
    let onSave: () -> Void
    @FocusState private var isTitleFocused: Bool

    private var reminderFireDate: Date? {
        guard let reminder else { return nil }
        return eventDate.addingTimeInterval(-reminder.timeInterval)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(isCreating
                ? L10n.text("新建事件", "New Event")
                : L10n.text("编辑事件", "Edit Event"))
                .font(.callout.weight(.semibold))

            TextField(L10n.text("事件标题", "Event Title"), text: $title)
                .textFieldStyle(LumaTextFieldStyle(height: 30))
                .focused($isTitleFocused)
                .onSubmit(onSave)

            HStack(spacing: 6) {
                Text(L10n.text("时间", "Time"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .frame(width: 34, alignment: .leading)
                DatePicker("", selection: $time, displayedComponents: .hourAndMinute)
                    .labelsHidden()
                    .datePickerStyle(.field)
            }

            HStack(spacing: 6) {
                Text(L10n.text("提醒", "Alert"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .frame(width: 34, alignment: .leading)
                Picker("", selection: $reminder) {
                    Text(L10n.text("不提醒", "No Reminder")).tag(CalendarReminderLead?.none)
                    ForEach(CalendarReminderLead.allCases) { lead in
                        Text(lead.title).tag(CalendarReminderLead?.some(lead))
                    }
                }
                .labelsHidden()
                .pickerStyle(.menu)
            }

            if reminder != nil, let reminderFireDate, reminderFireDate <= Date() {
                Text(L10n.text(
                    "提醒时间已过，保存后不会发送通知",
                    "The reminder time has passed; no notification will be sent"
                ))
                    .font(.caption2)
                    .foregroundStyle(.orange)
                    .fixedSize(horizontal: false, vertical: true)
            }

            HStack(spacing: 8) {
                if let onDelete {
                    Button(action: onDelete) {
                        Image(systemName: "trash")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(.red.opacity(0.8))
                    }
                    .buttonStyle(LumaIconButtonStyle(size: 28))
                    .help(L10n.text("删除事件", "Delete Event"))
                    .accessibilityLabel(L10n.text("删除事件", "Delete Event"))
                }
                Spacer(minLength: 0)
                Button(L10n.text("取消", "Cancel"), action: onCancel)
                    .buttonStyle(LumaTextButtonStyle(height: 28))
                Button(L10n.text("保存", "Save"), action: onSave)
                    .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 28))
                    .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .onAppear {
            DispatchQueue.main.async {
                isTitleFocused = true
            }
        }
    }
}

private struct LumaCalendarEventRow: View {
    let event: LumaCalendarEvent
    let onEdit: () -> Void
    let onDelete: () -> Void
    @State private var isHovering = false

    var body: some View {
        HStack(spacing: 4) {
            Button(action: onEdit) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(event.title)
                        .font(.system(size: 12, weight: .medium))
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)
                    HStack(spacing: 4) {
                        Text(LumaCalendarData.timeText(for: event.date))
                        Text("·")
                        Text(event.reminderLead?.title ?? L10n.text("不提醒", "No Reminder"))
                            .lineLimit(1)
                    }
                    .font(.system(size: 10))
                    .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if isHovering {
                Button(action: onDelete) {
                    Image(systemName: "trash")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.red.opacity(0.75))
                }
                .buttonStyle(LumaIconButtonStyle(size: 22))
                .help(L10n.text("删除事件", "Delete Event"))
                .accessibilityLabel(L10n.text("删除事件", "Delete Event"))
            }
        }
        .padding(.horizontal, 7)
        .padding(.vertical, 6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            isHovering ? LumaTone.hoverFill : LumaTone.controlFill,
            in: RoundedRectangle(cornerRadius: 8, style: .continuous)
        )
        .onHover { hovering in
            withAnimation(LumaMotion.quick) { isHovering = hovering }
        }
    }
}

enum CalendarNotificationSettings {
    /// 打开「系统设置 → 通知」里 Luma 的面板；不同系统版本的面板标识不同，逐个尝试。
    static func open() {
        let candidates = [
            "x-apple.systempreferences:com.apple.Notifications-Settings.extension",
            "x-apple.systempreferences:com.apple.preference.notifications"
        ]
        for candidate in candidates {
            guard let url = URL(string: candidate), NSWorkspace.shared.open(url) else { continue }
            return
        }
    }
}

private struct LumaCalendarYearMonthCard: View {
    let monthDate: Date
    let selectedDate: Date
    let today: Date
    let eventDays: Set<Date>
    let onSelect: (Date) -> Void

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 1), count: 7)

    private var days: [LumaCalendarDay] {
        LumaCalendarData.monthDays(containing: monthDate, today: today)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(LumaCalendarData.monthTitle(for: monthDate))
                .font(.caption.weight(.bold))
                .foregroundStyle(.primary)
                .padding(.leading, 3)

            LazyVGrid(columns: columns, spacing: 1) {
                ForEach(Array(LumaCalendarData.weekdaySymbols.enumerated()), id: \.offset) { index, weekday in
                    Text(weekday)
                        .font(.system(size: 8, weight: .semibold))
                        .foregroundStyle(index >= 5 ? .orange : .secondary)
                        .frame(maxWidth: .infinity, minHeight: 13)
                }

                ForEach(days) { day in
                    Button {
                        onSelect(day.date)
                    } label: {
                        LumaCalendarYearDayCell(
                            day: day,
                            isSelected: day.date == selectedDate,
                            hasEvents: eventDays.contains(day.date)
                        )
                    }
                    .buttonStyle(.plain)
                    .disabled(!day.isInDisplayedMonth)
                }
            }
        }
        .padding(7)
        .background(Color.primary.opacity(0.028), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
    }
}

private struct LumaCalendarYearDayCell: View {
    let day: LumaCalendarDay
    let isSelected: Bool
    let hasEvents: Bool

    private var numberColor: Color {
        if !day.isInDisplayedMonth { return .gray.opacity(0.55) }
        if day.holiday?.kind == .holiday || day.festival != nil { return .red }
        if day.isWeekend { return .orange }
        return .primary
    }

    private var markerColor: Color {
        if day.solarTerm != nil { return .green }
        if day.holiday?.kind == .workday { return .orange }
        return .red
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            RoundedRectangle(cornerRadius: 4, style: .continuous)
                .fill(isSelected ? Color.accentColor.opacity(0.16) : .clear)

            Text("\(day.dayNumber)")
                .font(.system(size: 10, weight: day.isToday ? .bold : .regular, design: .rounded))
                .foregroundStyle(numberColor)

            HStack(spacing: 2) {
                if day.marker != nil {
                    Circle()
                        .fill(markerColor)
                        .frame(width: 3, height: 3)
                }
                if hasEvents {
                    Circle()
                        .fill(Color.blue)
                        .frame(width: 3, height: 3)
                }
            }
            .offset(y: -1)
        }
        .frame(maxWidth: .infinity, minHeight: 17)
        .overlay {
            if day.isToday {
                RoundedRectangle(cornerRadius: 4, style: .continuous)
                    .stroke(Color.accentColor.opacity(0.7), lineWidth: 1)
            }
        }
    }
}

private struct LumaCalendarDayCell: View {
    let day: LumaCalendarDay
    let isSelected: Bool
    var eventCount: Int = 0
    let action: () -> Void

    private var numberColor: Color {
        if !day.isInDisplayedMonth { return .secondary }
        if day.holiday?.kind == .holiday || day.festival != nil { return .red }
        if day.isWeekend { return .orange }
        return .primary
    }

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(alignment: .top, spacing: 3) {
                    Text("\(day.dayNumber)")
                        .font(.system(size: 16, weight: day.isToday ? .bold : .medium, design: .rounded))
                        .foregroundStyle(numberColor)
                    Spacer(minLength: 0)
                    if day.isToday {
                        Circle()
                            .fill(Color.accentColor)
                            .frame(width: 5, height: 5)
                    }
                }

                Text(day.lunarText)
                    .font(.system(size: 10))
                    .foregroundStyle(day.isInDisplayedMonth ? .secondary : .tertiary)
                    .lineLimit(1)

                Text(day.marker ?? " ")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(
                        day.solarTerm != nil
                            ? .green
                            : (day.holiday?.kind == .workday ? .orange : .red)
                    )
                    .lineLimit(1)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 7)
            .padding(.vertical, 5)
            .frame(maxWidth: .infinity, minHeight: 62, alignment: .topLeading)
            .background(
                isSelected ? Color.accentColor.opacity(0.13) : Color.primary.opacity(day.isInDisplayedMonth ? 0.028 : 0.012),
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
            .overlay(alignment: .bottomTrailing) {
                if eventCount > 0 {
                    Circle()
                        .fill(Color.blue)
                        .frame(width: 5, height: 5)
                        .padding(.trailing, 6)
                        .padding(.bottom, 6)
                }
            }
            .overlay {
                if day.isToday {
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .stroke(Color.accentColor.opacity(0.65), lineWidth: 1)
                }
            }
            .opacity(day.isInDisplayedMonth ? 1 : 0.48)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(accessibilityLabel)
        .animation(LumaMotion.quick, value: isSelected)
    }

    private var accessibilityLabel: String {
        var values = [
            L10n.text("\(day.dayNumber)日", "Day \(day.dayNumber)"),
            day.lunarText
        ]
        if let label = day.label { values.append(label) }
        if eventCount > 0 {
            values.append(L10n.text("\(eventCount) 个事件", "\(eventCount) events"))
        }
        if day.isToday { values.append(L10n.text("今天", "Today")) }
        return values.joined(separator: L10n.text("，", ", "))
    }
}
