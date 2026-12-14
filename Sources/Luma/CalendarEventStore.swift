import Combine
import Foundation

/// 事件提醒的提前量。原始值是提前的分钟数，`atTime` 表示事件开始时提醒。
enum CalendarReminderLead: Int, CaseIterable, Identifiable, Codable {
    case atTime = 0
    case fiveMinutes = 5
    case fifteenMinutes = 15
    case thirtyMinutes = 30
    case oneHour = 60
    case oneDay = 1_440

    var id: Int { rawValue }

    var timeInterval: TimeInterval { TimeInterval(rawValue) * 60 }

    var title: String {
        switch self {
        case .atTime: L10n.text("准时", "At Time")
        case .fiveMinutes: L10n.text("提前 5 分钟", "5 Minutes Before")
        case .fifteenMinutes: L10n.text("提前 15 分钟", "15 Minutes Before")
        case .thirtyMinutes: L10n.text("提前 30 分钟", "30 Minutes Before")
        case .oneHour: L10n.text("提前 1 小时", "1 Hour Before")
        case .oneDay: L10n.text("提前 1 天", "1 Day Before")
        }
    }

    /// 通知正文里的相对描述。
    var offsetDescription: String {
        switch self {
        case .atTime: L10n.text("现在开始", "Starting now")
        case .fiveMinutes: L10n.text("5 分钟后开始", "Starts in 5 minutes")
        case .fifteenMinutes: L10n.text("15 分钟后开始", "Starts in 15 minutes")
        case .thirtyMinutes: L10n.text("30 分钟后开始", "Starts in 30 minutes")
        case .oneHour: L10n.text("1 小时后开始", "Starts in 1 hour")
        case .oneDay: L10n.text("1 天后开始", "Starts in 1 day")
        }
    }
}

struct LumaCalendarEvent: Identifiable, Equatable {
    let id: UUID
    var title: String
    var date: Date
    /// `nil` 表示只记录事件、不发送系统通知。
    var reminderLead: CalendarReminderLead?
    let createdAt: Date
    /// `nil` 表示一次性事件；非空时按规则重复（同步字段 `recurrence`）。
    var recurrence: CalendarRecurrence? = nil

    var reminderFireDate: Date? {
        guard let reminderLead else { return nil }
        return date.addingTimeInterval(-reminderLead.timeInterval)
    }
}

extension LumaCalendarEvent: Codable {
    private enum CodingKeys: String, CodingKey {
        case id
        case title
        case date
        case reminderLead
        case createdAt
        case recurrence
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(UUID.self, forKey: .id)
        title = try container.decode(String.self, forKey: .title)
        date = try container.decode(Date.self, forKey: .date)
        createdAt = try container.decode(Date.self, forKey: .createdAt)
        // 未来版本可能写入新的提前量；认不出的值按「不提醒」读取，别让整条事件报废。
        let rawLead = try? container.decode(Int.self, forKey: .reminderLead)
        reminderLead = rawLead.flatMap(CalendarReminderLead.init(rawValue:))
        let rawRecurrence = try? container.decodeIfPresent(String.self, forKey: .recurrence)
        recurrence = rawRecurrence.flatMap(CalendarRecurrence.init(rawValue:))
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(id, forKey: .id)
        try container.encode(title, forKey: .title)
        try container.encode(date, forKey: .date)
        try container.encodeIfPresent(reminderLead?.rawValue, forKey: .reminderLead)
        try container.encode(createdAt, forKey: .createdAt)
        try container.encodeIfPresent(recurrence?.rawValue, forKey: .recurrence)
    }
}

enum CalendarNotificationStatus: Equatable {
    case unknown
    case notDetermined
    case authorized
    case denied
}

/// 一条待排期的提醒。通知文案在这里就组装好，避免排期实现关心本地化。
struct CalendarScheduledReminder: Equatable {
    let eventID: UUID
    let fireDate: Date
    let title: String
    let subtitle: String
    let body: String
    /// 重复事件的某一次发生时刻；一次性事件为 nil。
    var occurrence: Date? = nil
}

/// 系统通知的注入点：真实实现走 `UNUserNotificationCenter`，测试用记录型假实现。
protocol CalendarReminderScheduling: AnyObject {
    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void)
    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void)
    func schedule(_ reminder: CalendarScheduledReminder)
    func cancel(eventIDs: [UUID])
    func cancelAll()
}

/// 点击通知后要求日历定位到某条事件。
struct CalendarEventFocusRequest: Equatable {
    let eventID: UUID
    let date: Date
}

/// 本地日历事件的唯一存储与提醒排期入口。
///
/// 事件写入本机带版本号的 JSON 文件（`Application Support/Luma/State/calendar-events.json`），
/// 不读写系统日历；旧版 `UserDefaults` 数据在首次启动时自动迁移。
/// 提醒通过 `UNCalendarNotificationTrigger` 交给通知中心，因此 Luma 退出后已经排期的提醒仍会送达。
final class CalendarEventStore: ObservableObject {
    static let storageKey = "luma.calendar.events.v1"
    static let fileName = "calendar-events.json"
    /// 通知中心对单个 App 的待发通知数量有上限；更远的事件保留在日历里，
    /// 下次重建排期（启动应用或修改事件）时再补上。
    static let maximumScheduledReminders = 60

    @Published private(set) var events: [LumaCalendarEvent] = []
    @Published private(set) var notificationStatus: CalendarNotificationStatus = .unknown
    /// 系统授权弹窗会抢走 key window；面板退场策略借此临时保持显示。
    @Published private(set) var isRequestingNotificationAuthorization = false
    @Published private(set) var focusRequest: CalendarEventFocusRequest?

    private let defaults: UserDefaults
    private let scheduler: CalendarReminderScheduling
    private let storageKey: String
    private let file: VersionedJSONFile
    private let now: () -> Date

    init(
        defaults: UserDefaults = .standard,
        scheduler: CalendarReminderScheduling,
        storageKey: String = CalendarEventStore.storageKey,
        storageDirectory: URL = LocalStateDirectory.defaultURL,
        now: @escaping () -> Date = Date.init
    ) {
        self.defaults = defaults
        self.scheduler = scheduler
        self.storageKey = storageKey
        self.file = VersionedJSONFile(fileName: Self.fileName, directory: storageDirectory)
        self.now = now
        load()
        resyncNotifications()
    }

    // MARK: - 查询

    func events(on day: Date) -> [LumaCalendarEvent] {
        events.filter { $0.occurs(on: day) }
    }

    func event(withID id: UUID) -> LumaCalendarEvent? {
        events.first { $0.id == id }
    }

    /// 通知权限提示只在确实存在提醒事件时出现，避免空日历打扰用户。
    var hasReminderEvents: Bool {
        events.contains { $0.reminderLead != nil }
    }

    // MARK: - 修改

    @discardableResult
    func addEvent(
        title: String,
        date: Date,
        reminderLead: CalendarReminderLead?,
        recurrence: CalendarRecurrence? = nil
    ) -> LumaCalendarEvent? {
        guard let value = normalizedTitle(title) else { return nil }
        let event = LumaCalendarEvent(
            id: UUID(),
            title: value,
            date: date,
            reminderLead: reminderLead,
            createdAt: now(),
            recurrence: recurrence
        )
        events.append(event)
        sortAndPersist()
        resyncNotifications()
        if !scheduledReminders(for: event, after: now()).isEmpty {
            requestNotificationAuthorizationIfNeeded()
        }
        return event
    }

    func updateEvent(
        id: UUID,
        title: String,
        date: Date,
        reminderLead: CalendarReminderLead?,
        recurrence: CalendarRecurrence? = nil
    ) {
        guard let index = events.firstIndex(where: { $0.id == id }),
              let value = normalizedTitle(title) else { return }
        // 先取出值再排序：改期可能改变数组顺序，排序后按下标取会拿到另一条事件。
        var updated = events[index]
        updated.title = value
        updated.date = date
        updated.reminderLead = reminderLead
        updated.recurrence = recurrence
        events[index] = updated
        sortAndPersist()
        scheduler.cancel(eventIDs: [id])
        resyncNotifications()
        if !scheduledReminders(for: updated, after: now()).isEmpty {
            requestNotificationAuthorizationIfNeeded()
        }
    }

    func removeEvent(id: UUID) {
        guard events.contains(where: { $0.id == id }) else { return }
        events.removeAll { $0.id == id }
        persist()
        // 单独取消已送达的通知，再重建其余待发提醒。
        scheduler.cancel(eventIDs: [id])
        resyncNotifications()
    }

    /// 同步引擎专用：用合并结果整体替换事件全集（协议 §6 应用路径）。
    /// 只做排序、持久化与提醒重建，不逐条触发授权请求；调用方保证记录合法。
    func replaceAll(_ values: [LumaCalendarEvent]) {
        events = sorted(values)
        persist()
        resyncNotifications()
    }

    // MARK: - 通知授权

    func refreshNotificationStatus() {
        scheduler.currentStatus { [weak self] status in
            self?.notificationStatus = status
        }
    }

    /// 第一次创建带提醒的事件时申请通知权限；已经拒绝过就不再弹系统框。
    func requestNotificationAuthorizationIfNeeded() {
        switch notificationStatus {
        case .authorized, .denied:
            return
        case .unknown, .notDetermined:
            break
        }
        scheduler.currentStatus { [weak self] status in
            guard let self else { return }
            self.notificationStatus = status
            switch status {
            case .authorized:
                self.resyncNotifications()
            case .notDetermined:
                self.isRequestingNotificationAuthorization = true
                self.scheduler.requestAuthorization { [weak self] result in
                    guard let self else { return }
                    self.isRequestingNotificationAuthorization = false
                    self.notificationStatus = result
                    if result == .authorized {
                        self.resyncNotifications()
                    }
                }
            case .unknown, .denied:
                break
            }
        }
    }

    // MARK: - 通知定位

    func requestFocus(on eventID: UUID) {
        guard let event = event(withID: eventID) else { return }
        let occurrence = event.upcomingOccurrences(after: now(), limit: 1).first ?? event.date
        focusRequest = CalendarEventFocusRequest(eventID: eventID, date: occurrence)
    }

    @discardableResult
    func consumeFocusRequest() -> CalendarEventFocusRequest? {
        defer { focusRequest = nil }
        return focusRequest
    }

    // MARK: - 排期

    /// 重建全部待发通知。启动时调用可以清掉上次运行遗留、但事件已被删除的提醒。
    func resyncNotifications() {
        scheduler.cancelAll()
        let reference = now()
        let reminders = events
            .flatMap { scheduledReminders(for: $0, after: reference) }
            .sorted { $0.fireDate < $1.fireDate }
            .prefix(Self.maximumScheduledReminders)
        for reminder in reminders {
            scheduler.schedule(reminder)
        }
    }

    private func scheduledReminders(
        for event: LumaCalendarEvent,
        after reference: Date
    ) -> [CalendarScheduledReminder] {
        guard let lead = event.reminderLead else { return [] }
        let occurrences: [Date]
        if event.recurrence == nil {
            guard event.reminderFireDate ?? .distantPast > reference else { return [] }
            occurrences = [event.date]
        } else {
            occurrences = event.upcomingOccurrences(after: reference, limit: Self.maximumScheduledReminders)
        }
        return occurrences.compactMap { occurrence in
            let fireDate = occurrence.addingTimeInterval(-lead.timeInterval)
            guard fireDate > reference else { return nil }
            let dateText = LumaCalendarData.shortDateTimeText(for: occurrence)
            let body: String
            if lead == .atTime {
                body = L10n.text("现在开始 · \(dateText)", "Starting now · \(dateText)")
            } else {
                body = L10n.text(
                    "\(lead.offsetDescription) · \(dateText)",
                    "\(lead.offsetDescription) · \(dateText)"
                )
            }
            return CalendarScheduledReminder(
                eventID: event.id,
                fireDate: fireDate,
                title: event.title,
                subtitle: L10n.text("Luma 日历", "Luma Calendar"),
                body: body,
                occurrence: event.recurrence == nil ? nil : occurrence
            )
        }
    }

    // MARK: - ICS 导入导出

    /// 导入 `.ics` 文本；UID 可解析为 UUID 时覆盖同名事件，否则新增。
    @discardableResult
    func importICS(_ text: String) -> Int {
        let imported = CalendarICS.importEvents(from: text)
        guard !imported.isEmpty else { return 0 }
        var byID = Dictionary(uniqueKeysWithValues: events.map { ($0.id, $0) })
        for event in imported {
            byID[event.id] = event
        }
        events = sorted(Array(byID.values))
        persist()
        resyncNotifications()
        if imported.contains(where: { $0.reminderLead != nil }) {
            requestNotificationAuthorizationIfNeeded()
        }
        return imported.count
    }

    func exportICS() -> String {
        CalendarICS.export(events: events)
    }

    // MARK: - 持久化

    private func load() {
        switch file.load() {
        case .payload(let data):
            if let decoded = Self.decodeEvents(from: data) {
                events = sorted(decoded)
            }
        case .missing:
            // 旧版把事件存在 UserDefaults；文件还不存在时读一次旧数据并迁移到文件。
            guard let legacy = defaults.data(forKey: storageKey),
                  let decoded = Self.decodeEvents(from: legacy) else { return }
            events = sorted(decoded)
            persist()
        case .unreadable, .unsupported:
            // 保留磁盘上的原文件，避免把损坏/更高版本的数据静默覆盖掉。
            return
        }
    }

    private static func decodeEvents(from data: Data) -> [LumaCalendarEvent]? {
        if let saved = try? JSONDecoder().decode([LumaCalendarEvent].self, from: data) {
            return saved
        }
        if let items = try? JSONDecoder().decode([LenientCalendarEvent].self, from: data) {
            // 个别条目损坏时保留仍可解析的事件，而不是让整个日历清空。
            return items.compactMap(\.event)
        }
        return nil
    }

    private func sorted(_ values: [LumaCalendarEvent]) -> [LumaCalendarEvent] {
        values.sorted { lhs, rhs in
            lhs.date == rhs.date ? lhs.createdAt < rhs.createdAt : lhs.date < rhs.date
        }
    }

    private func sortAndPersist() {
        events = sorted(events)
        persist()
    }

    private func persist() {
        guard let data = try? JSONEncoder().encode(events) else { return }
        do {
            try file.savePayload(data)
        } catch {
            NSLog("Luma calendar persistence failed: %@", error.localizedDescription)
        }
    }

    private func normalizedTitle(_ title: String) -> String? {
        let value = title.trimmingCharacters(in: .whitespacesAndNewlines)
        return value.isEmpty ? nil : value
    }
}

/// 逐条解码数组元素，坏条目解成 `nil` 而不影响同一数组里的其他事件。
private struct LenientCalendarEvent: Decodable {
    let event: LumaCalendarEvent?

    init(from decoder: Decoder) throws {
        event = try? LumaCalendarEvent(from: decoder)
    }
}
