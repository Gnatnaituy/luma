import AppKit
import SwiftUI
import UniformTypeIdentifiers

private enum LumaCalendarViewMode: String, CaseIterable {
    case week
    case month
    case year

    var title: String {
        switch self {
        case .week: L10n.text("周", "Week")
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
    @StateObject private var holidayData = HolidayDataStore.shared

    @State private var displayedMonth = LumaCalendarData.startOfMonth(Date())
    @State private var selectedDate = LumaCalendarData.startOfDay(Date())
    @State private var viewMode: LumaCalendarViewMode = .month
    @State private var editorMode: LumaCalendarEventEditor?
    @State private var draftTitle = ""
    @State private var draftTime = Date()
    @State private var draftReminder: CalendarReminderLead? = .fiveMinutes
    @State private var draftRecurrence: CalendarRecurrence?
    /// 待确认删除的事件；非空时弹出二次确认。
    @State private var pendingDeletion: LumaCalendarEvent?
    @State private var calendarNotice = ""
    @State private var isShowingNotice = false

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: dayCellSpacing), count: 7)
    }
    private let yearColumns = Array(repeating: GridItem(.flexible(), spacing: 10), count: 3)

    /// 月视图格子的高度与行距，窗口高度和事件区高度都按这组值推算。
    private let dayCellHeight: CGFloat = 58
    private let dayCellSpacing: CGFloat = 5
    private let weekdayRowHeight: CGFloat = 20
    private let gridSectionSpacing: CGFloat = 8
    private let legendRowHeight: CGFloat = 15
    /// 周视图只有一行，格子拉高后可以直接列出当天事件。
    private let weekCellHeight: CGFloat = 220

    private var days: [LumaCalendarDay] {
        LumaCalendarData.monthDays(containing: displayedMonth)
    }

    private var weekDays: [LumaCalendarDay] {
        LumaCalendarData.weekDays(containing: selectedDate)
    }

    /// 月/年/周视图共用的上方区域高度：年份视图内部滚动，避免把下方事件区挤出去。
    private var calendarContentHeight: CGFloat {
        switch viewMode {
        case .week:
            return weekdayRowHeight
                + gridSectionSpacing
                + weekCellHeight
                + gridSectionSpacing
                + legendRowHeight
        case .month, .year:
            let rowCount = CGFloat(max(1, days.count / 7))
            return weekdayRowHeight
                + gridSectionSpacing
                + rowCount * dayCellHeight
                + max(0, rowCount - 1) * dayCellSpacing
                + gridSectionSpacing
                + legendRowHeight
        }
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
        for day in days {
            let count = store.events(on: day.date).count
            if count > 0 { counts[day.date] = count }
        }
        return counts
    }

    /// 年视图按显示年份逐日展开重复事件。
    private var eventDays: Set<Date> {
        let year = Calendar.current.component(.year, from: displayedMonth)
        guard let start = LumaCalendarData.date(year: year, month: 1) else { return [] }
        let end = LumaCalendarData.addingYears(1, to: start)
        var result = Set<Date>()
        var day = start
        var safety = 0
        while day < end && safety < 370 {
            if !store.events(on: day).isEmpty {
                result.insert(LumaCalendarData.startOfDay(day))
            }
            guard let next = Calendar.current.date(byAdding: .day, value: 1, to: day) else { break }
            day = next
            safety += 1
        }
        return result
    }

    /// 周视图每一列直接列出当天事件（含重复事件的发生日）。
    private var eventsByDay: [Date: [LumaCalendarEvent]] {
        var result: [Date: [LumaCalendarEvent]] = [:]
        for day in weekDays {
            let events = store.events(on: day.date)
            if !events.isEmpty { result[day.date] = events }
        }
        return result
    }

    private var dayEvents: [LumaCalendarEvent] {
        store.events(on: selectedDate)
    }

    private var isCreatingEvent: Bool {
        if case .create = editorMode { return true }
        return false
    }

    var body: some View {
        VStack(spacing: 0) {
            toolbar
            Divider()

            HStack(alignment: .top, spacing: 0) {
                ZStack {
                    switch viewMode {
                    case .week:
                        weekGrid
                            .transition(LumaMotion.contentTransition)
                    case .month:
                        calendarGrid
                            .transition(LumaMotion.contentTransition)
                    case .year:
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
            .frame(height: calendarContentHeight, alignment: .top)
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .animation(LumaMotion.standard, value: calendarContentHeight)

            Divider()

            eventPanel
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .frame(maxHeight: .infinity, alignment: .top)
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
        .onChange(of: viewMode) { previousMode, mode in
            guard mode == .week else { return }
            if previousMode == .year,
               LumaCalendarData.startOfYear(selectedDate) == LumaCalendarData.startOfYear(displayedMonth) {
                // 年视图里点选的日期优先，切到周视图直接定位到它所在的那一周。
                displayedMonth = LumaCalendarData.startOfMonth(selectedDate)
            } else if !LumaCalendarData.isSameMonth(selectedDate, displayedMonth) {
                // 月视图翻到别的月份后切到周视图，以正在浏览的月份为准，而不是旧选中日。
                selectedDate = displayedMonth
            }
        }
        .onChange(of: store.focusRequest) { _, _ in
            applyFocusRequestIfNeeded()
        }
        .onChange(of: holidayData.lastUpdateMessage) { _, message in
            guard !message.isEmpty else { return }
            calendarNotice = message
            isShowingNotice = true
        }
        .alert(
            L10n.text("日历", "Calendar"),
            isPresented: $isShowingNotice
        ) {
            Button(L10n.text("好", "OK")) {}
        } message: {
            Text(calendarNotice)
        }
        .alert(
            L10n.text("删除事件？", "Delete Event?"),
            isPresented: isConfirmingDeletion,
            presenting: pendingDeletion
        ) { event in
            Button(L10n.text("删除", "Delete"), role: .destructive) {
                deleteEvent(event)
            }
            Button(L10n.text("取消", "Cancel"), role: .cancel) {}
        } message: { event in
            Text(L10n.text(
                "将删除「\(event.title)」（\(LumaCalendarData.shortDateTimeText(for: event.date))），已排期的提醒会一并取消。",
                "Delete \"\(event.title)\" (\(LumaCalendarData.shortDateTimeText(for: event.date)))? Its scheduled reminder will also be canceled."
            ))
        }
    }

    private var toolbar: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(toolbarTitle)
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
            .frame(width: 128)
            .help(L10n.text("切换周、月或年视图", "Switch between week, month, and year views"))

            Button {
                let today = LumaCalendarData.startOfDay(Date())
                displayedMonth = LumaCalendarData.startOfMonth(today)
                selectedDate = today
            } label: {
                Text(L10n.text("今天", "Today"))
            }
            .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 30))

            Button {
                moveCalendar(by: -1)
            } label: {
                Image(systemName: "chevron.left")
            }
            .buttonStyle(LumaIconButtonStyle(size: 30))
            .help(previousNavigationHelp)

            Button {
                moveCalendar(by: 1)
            } label: {
                Image(systemName: "chevron.right")
            }
            .buttonStyle(LumaIconButtonStyle(size: 30))
            .help(nextNavigationHelp)

            Menu {
                Button {
                    importICS()
                } label: {
                    Label(L10n.text("导入 .ics…", "Import .ics…"), systemImage: "square.and.arrow.down")
                }
                Button {
                    exportICS()
                } label: {
                    Label(L10n.text("导出 .ics…", "Export .ics…"), systemImage: "square.and.arrow.up")
                }
                Divider()
                Button {
                    holidayData.updateFromNetwork()
                } label: {
                    Label(
                        holidayData.isUpdating
                            ? L10n.text("正在更新节假日数据…", "Updating holiday data…")
                            : L10n.text("更新节假日数据", "Update Holiday Data"),
                        systemImage: "arrow.triangle.2.circlepath"
                    )
                }
                .disabled(holidayData.isUpdating)
            } label: {
                Image(systemName: "ellipsis.circle")
            }
            .menuStyle(.borderlessButton)
            .fixedSize()
            .help(L10n.text("导入导出与节假日数据", "Import, export, and holiday data"))
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 12)
        .animation(LumaMotion.quick, value: viewMode)
        .animation(LumaMotion.standard, value: displayedMonth)
    }

    private var toolbarTitle: String {
        switch viewMode {
        case .week: LumaCalendarData.weekTitle(for: selectedDate)
        case .month: LumaCalendarData.monthTitle(for: displayedMonth)
        case .year: LumaCalendarData.yearTitle(for: displayedMonth)
        }
    }

    private var previousNavigationHelp: String {
        switch viewMode {
        case .week: L10n.text("上一周", "Previous Week")
        case .month: L10n.text("上个月", "Previous Month")
        case .year: L10n.text("上一年", "Previous Year")
        }
    }

    private var nextNavigationHelp: String {
        switch viewMode {
        case .week: L10n.text("下一周", "Next Week")
        case .month: L10n.text("下个月", "Next Month")
        case .year: L10n.text("下一年", "Next Year")
        }
    }

    private func moveCalendar(by value: Int) {
        switch viewMode {
        case .week:
            let target = LumaCalendarData.addingWeeks(value, to: selectedDate)
            selectedDate = target
            displayedMonth = LumaCalendarData.startOfMonth(target)
        case .month:
            displayedMonth = LumaCalendarData.addingMonths(value, to: displayedMonth)
        case .year:
            displayedMonth = LumaCalendarData.addingYears(value, to: displayedMonth)
        }
    }

    private var weekdayHeader: some View {
        LazyVGrid(columns: columns, spacing: dayCellSpacing) {
            ForEach(Array(LumaCalendarData.weekdaySymbols.enumerated()), id: \.offset) { index, weekday in
                Text(weekday)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(index >= 5 ? .orange : .secondary)
                    .frame(maxWidth: .infinity, minHeight: weekdayRowHeight)
            }
        }
    }

    private var calendarLegend: some View {
        HStack(spacing: 14) {
            legend(color: .accentColor, title: L10n.text("今天", "Today"))
            eventLegend
            legend(color: .green, title: L10n.text("节气", "Solar Term"))
            legend(color: .red, title: L10n.text("节假日", "Holiday"))
            legend(color: .orange, title: L10n.text("调休上班", "Make-up Workday"))
            Spacer()
        }
        .font(.caption2)
        .foregroundStyle(.secondary)
        .padding(.top, 4)
    }

    private var calendarGrid: some View {
        VStack(spacing: gridSectionSpacing) {
            weekdayHeader

            LazyVGrid(columns: columns, spacing: dayCellSpacing) {
                ForEach(days) { day in
                    LumaCalendarDayCell(
                        day: day,
                        isSelected: day.date == selectedDate,
                        eventCount: eventCountsByDay[day.date] ?? 0,
                        height: dayCellHeight
                    ) {
                        selectedDate = day.date
                        if !day.isInDisplayedMonth {
                            displayedMonth = LumaCalendarData.startOfMonth(day.date)
                        }
                    }
                }
            }

            calendarLegend
        }
    }

    private var weekGrid: some View {
        VStack(spacing: gridSectionSpacing) {
            weekdayHeader

            LazyVGrid(columns: columns, spacing: dayCellSpacing) {
                ForEach(weekDays) { day in
                    LumaCalendarWeekDayCell(
                        day: day,
                        isSelected: day.date == selectedDate,
                        events: eventsByDay[day.date] ?? [],
                        height: weekCellHeight
                    ) {
                        selectedDate = day.date
                        displayedMonth = LumaCalendarData.startOfMonth(day.date)
                    }
                }
            }

            calendarLegend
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

    private var eventLegend: some View {
        HStack(spacing: 4) {
            Image(systemName: "bell.fill")
                .font(.system(size: 7, weight: .bold))
                .foregroundStyle(Color.blue)
            Text(L10n.text("事件", "Event"))
        }
    }

    // MARK: - 日期详情

    private var selectedDaySummary: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(L10n.text("日期详情", "Date Details"))
                .font(.headline)

            VStack(alignment: .leading, spacing: 3) {
                Text("\(selectedDay.dayNumber)")
                    .font(.system(size: 38, weight: .bold, design: .rounded))
                    .foregroundStyle(selectedDay.isWeekend ? .orange : .primary)
                Text(LumaCalendarData.fullDateText(for: selectedDay.date))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Divider()

            dayAnnotationRows

            Spacer(minLength: 4)
        }
        .padding(.leading, 18)
        .padding(.top, 2)
        .animation(LumaMotion.quick, value: selectedDate)
    }

    // MARK: - 当天事件

    private var eventPanel: some View {
        VStack(alignment: .leading, spacing: 8) {
            eventPanelHeader

            notificationHint

            if isCreatingEvent {
                eventEditor(mode: .create)
                    .transition(LumaMotion.rowTransition)
            }

            if dayEvents.isEmpty {
                emptyEventPlaceholder
            } else {
                ScrollView {
                    LazyVStack(spacing: 4) {
                        ForEach(dayEvents) { event in
                            if editorMode == .edit(event.id) {
                                eventEditor(mode: .edit(event.id))
                                    .transition(LumaMotion.rowTransition)
                            } else {
                                LumaCalendarEventRow(
                                    event: event,
                                    onEdit: { beginEditing(event) },
                                    onDelete: { pendingDeletion = event }
                                )
                                .transition(LumaMotion.rowTransition)
                            }
                        }
                    }
                }
            }
        }
        .frame(maxHeight: .infinity, alignment: .top)
        .animation(LumaMotion.quick, value: dayEvents.map(\.id))
        .animation(LumaMotion.quick, value: editorMode)
    }

    private var eventPanelHeader: some View {
        HStack(spacing: 6) {
            Image(systemName: "bell.badge")
                .font(.system(size: 10, weight: .semibold))
            Text(L10n.text("事件提醒", "Reminders"))
                .font(.caption.weight(.semibold))
            Text("·")
                .font(.caption2)
                .foregroundStyle(.tertiary)
            Text(LumaCalendarData.fullDateText(for: selectedDay.date))
                .font(.caption)
                .foregroundStyle(.secondary)
            if !dayEvents.isEmpty {
                Text("·")
                    .font(.caption2)
                    .foregroundStyle(.tertiary)
                Text(L10n.text(
                    "\(dayEvents.count) 个事件",
                    "\(dayEvents.count) \(dayEvents.count == 1 ? "event" : "events")"
                ))
                    .font(.caption2)
                    .foregroundStyle(.tertiary)
            }
            Spacer(minLength: 8)
            if !isCreatingEvent {
                Button { beginCreating() } label: {
                    Label(L10n.text("添加事件", "Add Event"), systemImage: "plus")
                }
                .buttonStyle(LumaTextButtonStyle(height: 26))
                .help(L10n.text("添加事件提醒", "Add Event Reminder"))
            }
        }
        .foregroundStyle(.secondary)
    }

    private var emptyEventPlaceholder: some View {
        VStack(spacing: 6) {
            Image(systemName: "calendar.badge.plus")
                .font(.system(size: 18, weight: .light))
            Text(L10n.text("当天还没有事件", "No events for this day"))
                .font(.caption)
        }
        .foregroundStyle(.tertiary)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    @ViewBuilder
    private var notificationHint: some View {
        if store.hasReminderEvents {
            switch store.notificationStatus {
            case .denied:
                HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.system(size: 10, weight: .semibold))
                    Text(L10n.text(
                        "系统通知已关闭，提醒不会送达",
                        "Notifications are off, so reminders will not appear"
                    ))
                        .font(.caption2)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 8)
                    Button(L10n.text("打开通知设置", "Open Notification Settings")) {
                        CalendarNotificationSettings.open()
                    }
                    .buttonStyle(LumaTextButtonStyle(height: 24))
                }
                .foregroundStyle(.orange)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(
                    Color.orange.opacity(0.08),
                    in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                )
            case .notDetermined:
                HStack(spacing: 8) {
                    Image(systemName: "bell.slash")
                        .font(.system(size: 10, weight: .semibold))
                    Text(L10n.text(
                        "开启通知后，事件提醒才会送达",
                        "Enable notifications to receive reminders"
                    ))
                        .font(.caption2)
                    Spacer(minLength: 8)
                    Button(L10n.text("开启通知", "Enable Notifications")) {
                        store.requestNotificationAuthorizationIfNeeded()
                    }
                    .buttonStyle(LumaTextButtonStyle(height: 24))
                }
                .foregroundStyle(.secondary)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(
                    Color.primary.opacity(0.035),
                    in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                )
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
        LumaCalendarEventEditorRow(
            isCreating: mode == .create,
            title: $draftTitle,
            time: $draftTime,
            reminder: $draftReminder,
            recurrence: $draftRecurrence,
            eventDate: draftEventDate,
            onDelete: deleteAction(for: mode),
            onCancel: closeEditor,
            onSave: saveDraft
        )
    }

    private func deleteAction(for mode: LumaCalendarEventEditor) -> (() -> Void)? {
        guard case .edit(let id) = mode else { return nil }
        return {
            if let event = store.event(withID: id) {
                pendingDeletion = event
            }
        }
    }

    private var isConfirmingDeletion: Binding<Bool> {
        Binding(
            get: { pendingDeletion != nil },
            set: { isPresented in
                if !isPresented { pendingDeletion = nil }
            }
        )
    }

    private func deleteEvent(_ event: LumaCalendarEvent) {
        store.removeEvent(id: event.id)
        if case .edit(let id) = editorMode, id == event.id {
            closeEditor()
        }
        pendingDeletion = nil
    }

    private var draftEventDate: Date {
        LumaCalendarData.combining(day: selectedDate, time: draftTime)
    }

    private func beginCreating() {
        draftTitle = ""
        draftTime = LumaCalendarData.defaultEventTime(for: selectedDate)
        draftReminder = .fiveMinutes
        draftRecurrence = nil
        editorMode = .create
    }

    private func beginEditing(_ event: LumaCalendarEvent) {
        draftTitle = event.title
        draftTime = event.date
        draftReminder = event.reminderLead
        draftRecurrence = event.recurrence
        editorMode = .edit(event.id)
    }

    private func saveDraft() {
        let title = draftTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty, let editorMode else { return }
        let date = draftEventDate
        switch editorMode {
        case .create:
            store.addEvent(
                title: title,
                date: date,
                reminderLead: draftReminder,
                recurrence: draftRecurrence
            )
        case .edit(let id):
            store.updateEvent(
                id: id,
                title: title,
                date: date,
                reminderLead: draftReminder,
                recurrence: draftRecurrence
            )
        }
        closeEditor()
    }

    private func closeEditor() {
        editorMode = nil
    }

    // MARK: - ICS 导入导出与节假日更新

    private func importICS() {
        let panel = NSOpenPanel()
        if let type = UTType(filenameExtension: "ics") {
            panel.allowedContentTypes = [type]
        }
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            let text = try String(contentsOf: url, encoding: .utf8)
            let count = store.importICS(text)
            calendarNotice = count > 0
                ? L10n.text("已导入 \(count) 个事件", "Imported \(count) events")
                : L10n.text("没有找到可导入的事件", "No importable events found")
        } catch {
            calendarNotice = L10n.text(
                "导入失败：\(error.localizedDescription)",
                "Import failed: \(error.localizedDescription)"
            )
        }
        isShowingNotice = true
    }

    private func exportICS() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "Luma-Calendar.ics"
        if let type = UTType(filenameExtension: "ics") {
            panel.allowedContentTypes = [type]
        }
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try store.exportICS().write(to: url, atomically: true, encoding: .utf8)
            calendarNotice = L10n.text(
                "已导出到 \(url.lastPathComponent)",
                "Exported to \(url.lastPathComponent)"
            )
        } catch {
            calendarNotice = L10n.text(
                "导出失败：\(error.localizedDescription)",
                "Export failed: \(error.localizedDescription)"
            )
        }
        isShowingNotice = true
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

struct LumaCalendarEventEditorRow: View {
    let isCreating: Bool
    @Binding var title: String
    @Binding var time: Date
    @Binding var reminder: CalendarReminderLead?
    @Binding var recurrence: CalendarRecurrence?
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

    private var isReminderOverdue: Bool {
        guard let reminderFireDate else { return false }
        return reminderFireDate <= Date()
    }

    private var trimmedTitle: String {
        title.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        HStack(spacing: 8) {
            Text(isCreating
                ? L10n.text("新建事件", "New Event")
                : L10n.text("编辑事件", "Edit Event"))
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
                .fixedSize()

            TextField(L10n.text("事件标题", "Event Title"), text: $title)
                .textFieldStyle(LumaTextFieldStyle(height: 28))
                .focused($isTitleFocused)
                .onSubmit(onSave)
                .frame(minWidth: 160, maxWidth: .infinity)

            DatePicker("", selection: $time, displayedComponents: .hourAndMinute)
                .labelsHidden()
                .datePickerStyle(.field)
                .fixedSize()
                .help(L10n.text("事件时间", "Event Time"))
                .accessibilityLabel(L10n.text("事件时间", "Event Time"))

            Picker("", selection: $reminder) {
                Text(L10n.text("不提醒", "No Reminder")).tag(CalendarReminderLead?.none)
                ForEach(CalendarReminderLead.allCases) { lead in
                    Text(lead.title).tag(CalendarReminderLead?.some(lead))
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            .fixedSize()
            .help(L10n.text("提醒时间", "Reminder"))
            .accessibilityLabel(L10n.text("提醒时间", "Reminder"))

            Picker("", selection: $recurrence) {
                Text(L10n.text("不重复", "Never")).tag(CalendarRecurrence?.none)
                ForEach(CalendarRecurrence.allCases) { rule in
                    Text(rule.title).tag(CalendarRecurrence?.some(rule))
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            .fixedSize()
            .help(L10n.text("重复", "Repeat"))
            .accessibilityLabel(L10n.text("重复", "Repeat"))

            if isReminderOverdue {
                Image(systemName: "exclamationmark.circle.fill")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(.orange)
                    .help(L10n.text(
                        "提醒时间已过，保存后不会发送通知",
                        "The reminder time has passed; no notification will be sent"
                    ))
                    .accessibilityLabel(L10n.text(
                        "提醒时间已过，保存后不会发送通知",
                        "The reminder time has passed; no notification will be sent"
                    ))
            }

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

            Button(L10n.text("取消", "Cancel"), action: onCancel)
                .buttonStyle(LumaTextButtonStyle(height: 28))

            Button(L10n.text("保存", "Save"), action: onSave)
                .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 28))
                .disabled(trimmedTitle.isEmpty)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(
            LumaTone.controlFill,
            in: RoundedRectangle(cornerRadius: LumaRadius.control, style: .continuous)
        )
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

    private var eventDetailText: String {
        let reminder = event.reminderLead?.title ?? L10n.text("不提醒", "No Reminder")
        guard let recurrence = event.recurrence else { return reminder }
        return recurrence.title + L10n.text(" · ", " · ") + reminder
    }

    var body: some View {
        HStack(spacing: 10) {
            HStack(spacing: 10) {
                Text(LumaCalendarData.timeText(for: event.date))
                    .font(.system(size: 11, weight: .semibold, design: .rounded))
                    .monospacedDigit()
                    .foregroundStyle(Color.blue.opacity(0.9))
                    .lineLimit(1)
                    .frame(width: 56, alignment: .leading)

                Text(event.title)
                    .font(.system(size: 12, weight: .medium))
                    .lineLimit(1)
                    .multilineTextAlignment(.leading)

                Spacer(minLength: 8)

                Text(eventDetailText)
                    .font(.system(size: 10))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            HStack(spacing: 4) {
                Button(action: onEdit) {
                    Image(systemName: "pencil")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(LumaIconButtonStyle(size: 22))
                .help(L10n.text("编辑事件", "Edit Event"))
                .accessibilityLabel(L10n.text("编辑事件", "Edit Event"))

                Button(action: onDelete) {
                    Image(systemName: "trash")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.red.opacity(0.75))
                }
                .buttonStyle(LumaIconButtonStyle(size: 22))
                .help(L10n.text("删除事件", "Delete Event"))
                .accessibilityLabel(L10n.text("删除事件", "Delete Event"))
            }
            .opacity(isHovering ? 1 : 0)
            .allowsHitTesting(isHovering)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .frame(maxWidth: .infinity, minHeight: 30, alignment: .leading)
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

    private var backgroundFill: Color {
        if isSelected { return Color.accentColor.opacity(0.16) }
        // 年视图格子很小，光靠圆点不够显眼，事件日期再铺一层浅蓝底。
        if hasEvents { return Color.blue.opacity(0.14) }
        return .clear
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            RoundedRectangle(cornerRadius: 4, style: .continuous)
                .fill(backgroundFill)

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
                        .frame(width: 4, height: 4)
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
    var height: CGFloat = 62
    let action: () -> Void

    private var numberColor: Color {
        if !day.isInDisplayedMonth { return .secondary }
        if day.holiday?.kind == .holiday || day.festival != nil { return .red }
        if day.isWeekend { return .orange }
        return .primary
    }

    private var markerColor: Color {
        if day.solarTerm != nil { return .green }
        if day.holiday?.kind == .workday { return .orange }
        return .red
    }

    /// 「有提醒」的醒目提示：蓝底铃铛（多个事件时带数量），比原来的 5 pt 圆点更容易扫到。
    private var eventBadge: some View {
        HStack(spacing: 2) {
            Image(systemName: "bell.fill")
                .font(.system(size: 8, weight: .bold))
            Text("\(eventCount)")
                .font(.system(size: 9, weight: .bold, design: .rounded))
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 4.5)
        .padding(.vertical, 1.5)
        .background(Color.blue, in: Capsule(style: .continuous))
        .fixedSize()
        .accessibilityHidden(true)
    }

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(alignment: .top, spacing: 4) {
                    Text("\(day.dayNumber)")
                        .font(.system(size: 16, weight: day.isToday ? .bold : .medium, design: .rounded))
                        .foregroundStyle(numberColor)
                    Spacer(minLength: 0)
                    if eventCount > 0 {
                        eventBadge
                    }
                    if day.isToday {
                        Circle()
                            .fill(Color.accentColor)
                            .frame(width: 5, height: 5)
                            .padding(.top, 3)
                    }
                }

                Text(day.lunarText)
                    .font(.system(size: 10))
                    .foregroundStyle(day.isInDisplayedMonth ? .secondary : .tertiary)
                    .lineLimit(1)

                Text(day.marker ?? " ")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(markerColor)
                    .lineLimit(1)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 7)
            .padding(.vertical, 5)
            .frame(maxWidth: .infinity, minHeight: height, alignment: .topLeading)
            .background(
                isSelected ? Color.accentColor.opacity(0.13) : Color.primary.opacity(day.isInDisplayedMonth ? 0.028 : 0.012),
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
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

private struct LumaCalendarWeekDayCell: View {
    let day: LumaCalendarDay
    let isSelected: Bool
    let events: [LumaCalendarEvent]
    var height: CGFloat = 220
    let action: () -> Void

    /// 格子高度有限，更多事件留给下方事件列表展示。
    private let eventLimit = 5

    private var numberColor: Color {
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
        Button(action: action) {
            VStack(alignment: .leading, spacing: 5) {
                HStack(alignment: .top, spacing: 4) {
                    Text("\(day.dayNumber)")
                        .font(.system(size: 22, weight: day.isToday ? .bold : .medium, design: .rounded))
                        .foregroundStyle(numberColor)
                    Spacer(minLength: 0)
                    if day.isToday {
                        Circle()
                            .fill(Color.accentColor)
                            .frame(width: 5, height: 5)
                            .padding(.top, 5)
                    }
                }

                Text(day.lunarText)
                    .font(.system(size: 10))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)

                Text(day.marker ?? " ")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(markerColor)
                    .lineLimit(1)

                if !events.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        ForEach(events.prefix(eventLimit)) { event in
                            eventEntry(event)
                        }
                        if events.count > eventLimit {
                            Text(L10n.text(
                                "还有 \(events.count - eventLimit) 个",
                                "\(events.count - eventLimit) more"
                            ))
                                .font(.system(size: 9))
                                .foregroundStyle(.tertiary)
                                .lineLimit(1)
                        }
                    }
                    .padding(.top, 3)
                }

                Spacer(minLength: 0)
            }
            .padding(.horizontal, 7)
            .padding(.vertical, 7)
            .frame(maxWidth: .infinity, minHeight: height, alignment: .topLeading)
            .background(
                isSelected ? Color.accentColor.opacity(0.13) : Color.primary.opacity(0.028),
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
            .overlay {
                if day.isToday {
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .stroke(Color.accentColor.opacity(0.65), lineWidth: 1)
                }
            }
        }
        .buttonStyle(.plain)
        .accessibilityLabel(accessibilityLabel)
        .animation(LumaMotion.quick, value: isSelected)
    }

    private func eventEntry(_ event: LumaCalendarEvent) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            Text(event.title)
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(.primary)
                .lineLimit(1)
            Text(LumaCalendarData.timeText(for: event.date))
                .font(.system(size: 8.5, weight: .semibold, design: .rounded))
                .monospacedDigit()
                .foregroundStyle(Color.blue.opacity(0.85))
                .lineLimit(1)
        }
    }

    private var accessibilityLabel: String {
        var values = [
            L10n.text("\(day.dayNumber)日", "Day \(day.dayNumber)"),
            day.lunarText
        ]
        if let label = day.label { values.append(label) }
        if !events.isEmpty {
            values.append(L10n.text("\(events.count) 个事件", "\(events.count) events"))
        }
        if day.isToday { values.append(L10n.text("今天", "Today")) }
        return values.joined(separator: L10n.text("，", ", "))
    }
}
