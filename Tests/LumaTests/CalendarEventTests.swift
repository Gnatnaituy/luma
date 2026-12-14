import Foundation
import Testing

@testable import Luma

@Suite
struct CalendarEventTests {
    @Test
    func eventsPersistAndFilterByDay() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 5, 1, 12, 0)
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        let morning = try #require(store.addEvent(
            title: "  晨会  ",
            date: makeDate(2026, 5, 20, 9, 30),
            reminderLead: .atTime
        ))
        let afternoon = try #require(store.addEvent(
            title: "复盘",
            date: makeDate(2026, 5, 20, 15, 0),
            reminderLead: nil
        ))
        let nextDay = try #require(store.addEvent(
            title: "体检",
            date: makeDate(2026, 5, 21, 8, 0),
            reminderLead: .oneDay
        ))

        #expect(morning.title == "晨会", "titles are trimmed before saving")
        #expect(store.events.count == 3)
        #expect(store.events(on: makeDate(2026, 5, 20, 0, 0)).map(\.title) == ["晨会", "复盘"])
        #expect(store.events(on: makeDate(2026, 5, 21, 0, 0)).map(\.id) == [nextDay.id])
        #expect(store.event(withID: afternoon.id)?.reminderLead == nil)

        let reloaded = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        #expect(reloaded.events == store.events, "events survive a store reload")
    }

    @Test
    func remindersScheduleAheadOfTheEvent() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        scheduler.status = .authorized
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        let event = try #require(store.addEvent(
            title: "评审",
            date: makeDate(2026, 6, 1, 14, 30),
            reminderLead: .fifteenMinutes
        ))

        #expect(scheduler.scheduled.count == 1)
        let reminder = try #require(scheduler.scheduled.first)
        #expect(reminder.eventID == event.id)
        #expect(reminder.fireDate == makeDate(2026, 6, 1, 14, 15))
        #expect(reminder.title == "评审")
        #expect(scheduler.authorizationRequests == 0, "an already authorized app is not asked again")
    }

    @Test
    func pastRemindersAreNotScheduled() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        store.addEvent(
            title: "已经结束",
            date: makeDate(2026, 6, 1, 11, 0),
            reminderLead: .fifteenMinutes
        )
        #expect(scheduler.scheduled.isEmpty, "past reminders are not handed to the notification center")

        store.addEvent(
            title: "不提醒",
            date: makeDate(2026, 6, 1, 13, 0),
            reminderLead: nil
        )
        #expect(scheduler.scheduled.isEmpty)

        store.addEvent(
            title: "马上开始",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: .atTime
        )
        #expect(scheduler.scheduled.count == 1)
        #expect(scheduler.scheduled.first?.fireDate == makeDate(2026, 6, 1, 14, 0))
    }

    @Test
    func editingAndDeletingCancelNotifications() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        let event = try #require(store.addEvent(
            title: "评审",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: .atTime
        ))
        #expect(scheduler.scheduled.count == 1)

        store.updateEvent(
            id: event.id,
            title: "评审（改期）",
            date: makeDate(2026, 6, 1, 16, 0),
            reminderLead: .thirtyMinutes
        )
        #expect(scheduler.canceledEventIDs.contains(event.id))
        let updated = try #require(store.event(withID: event.id))
        #expect(updated.title == "评审（改期）")
        #expect(scheduler.scheduled.count == 1)
        #expect(scheduler.scheduled.first?.fireDate == makeDate(2026, 6, 1, 15, 30))

        store.removeEvent(id: event.id)
        #expect(store.events.isEmpty)
        #expect(scheduler.canceledEventIDs.filter { $0 == event.id }.count >= 2)
        #expect(scheduler.scheduled.isEmpty)
    }

    @Test
    func editingAnEventKeepsItsReminderWhenOrderChanges() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 8, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        let morning = try #require(store.addEvent(
            title: "早会",
            date: makeDate(2026, 6, 1, 9, 0),
            reminderLead: .atTime
        ))
        store.addEvent(
            title: "午会",
            date: makeDate(2026, 6, 1, 12, 0),
            reminderLead: .atTime
        )

        // 改到当天更晚的时段：事件在数组里的位置会变，提醒必须跟着改后的事件走。
        store.updateEvent(
            id: morning.id,
            title: "早会（改到下午）",
            date: makeDate(2026, 6, 1, 15, 0),
            reminderLead: .atTime
        )

        let scheduled = scheduler.scheduled.sorted { $0.fireDate < $1.fireDate }
        #expect(scheduled.map(\.title) == ["午会", "早会（改到下午）"])
        #expect(scheduled.map(\.fireDate) == [
            makeDate(2026, 6, 1, 12, 0),
            makeDate(2026, 6, 1, 15, 0)
        ])
    }

    @Test
    func eventsWithoutRemindersDoNotAskForAuthorization() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        scheduler.status = .notDetermined
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        store.addEvent(
            title: "只记录",
            date: makeDate(2026, 6, 1, 18, 0),
            reminderLead: nil
        )
        #expect(scheduler.authorizationRequests == 0, "events without a reminder never prompt")
        #expect(store.notificationStatus == .unknown)

        store.addEvent(
            title: "提醒时间已过",
            date: makeDate(2026, 6, 1, 11, 0),
            reminderLead: .atTime
        )
        #expect(scheduler.authorizationRequests == 0, "a past reminder cannot be delivered, so no prompt")
    }

    @Test
    func authorizationIsRequestedOnlyWhenNeeded() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let scheduler = RecordingCalendarReminderScheduler()
        scheduler.status = .notDetermined
        scheduler.authorizationResult = .authorized
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )

        store.addEvent(
            title: "评审",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: .fiveMinutes
        )
        #expect(scheduler.authorizationRequests == 1)
        #expect(store.notificationStatus == .authorized)

        store.addEvent(
            title: "第二次",
            date: makeDate(2026, 6, 1, 15, 0),
            reminderLead: .fiveMinutes
        )
        #expect(scheduler.authorizationRequests == 1, "authorization is only requested once")

        let (deniedDefaults, deniedName) = makeDefaults()
        defer { deniedDefaults.removePersistentDomain(forName: deniedName) }
        let deniedScheduler = RecordingCalendarReminderScheduler()
        deniedScheduler.status = .denied
        let deniedStore = CalendarEventStore(
            defaults: deniedDefaults,
            scheduler: deniedScheduler,
            storageDirectory: testStorageDirectory(for: deniedDefaults),
            now: { now }
        )
        deniedStore.addEvent(
            title: "被拒",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: .fiveMinutes
        )
        #expect(deniedScheduler.authorizationRequests == 0, "a denied app is not prompted again")
        #expect(deniedStore.notificationStatus == .denied)
        #expect(!deniedStore.isRequestingNotificationAuthorization)

        let rejectedScheduler = RecordingCalendarReminderScheduler()
        rejectedScheduler.status = .notDetermined
        rejectedScheduler.authorizationResult = .denied
        let (rejectedDefaults, rejectedName) = makeDefaults()
        defer { rejectedDefaults.removePersistentDomain(forName: rejectedName) }
        let rejectedStore = CalendarEventStore(
            defaults: rejectedDefaults,
            scheduler: rejectedScheduler,
            storageDirectory: testStorageDirectory(for: rejectedDefaults),
            now: { now }
        )
        rejectedStore.addEvent(
            title: "用户拒绝",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: .fiveMinutes
        )
        #expect(rejectedScheduler.authorizationRequests == 1)
        #expect(rejectedStore.notificationStatus == .denied)
        #expect(!rejectedStore.isRequestingNotificationAuthorization)
    }

    @Test
    func focusRequestRoundTrip() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        let event = try #require(store.addEvent(
            title: "评审",
            date: makeDate(2026, 6, 1, 14, 0),
            reminderLead: nil
        ))

        store.requestFocus(on: event.id)
        #expect(store.focusRequest?.eventID == event.id)
        #expect(store.focusRequest?.date == event.date)
        #expect(store.consumeFocusRequest()?.eventID == event.id)
        #expect(store.focusRequest == nil, "a focus request is consumed only once")

        store.requestFocus(on: UUID())
        #expect(store.focusRequest == nil, "unknown events are ignored")
    }

    @Test
    func distantRemindersAreCappedButEventsRemain() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let liveScheduler = RecordingCalendarReminderScheduler()
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: liveScheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        for index in 0..<(CalendarEventStore.maximumScheduledReminders + 5) {
            store.addEvent(
                title: "事件 \(index)",
                date: now.addingTimeInterval(TimeInterval((index + 1) * 3_600)),
                reminderLead: .atTime
            )
        }
        #expect(store.events.count == CalendarEventStore.maximumScheduledReminders + 5)
        #expect(
            liveScheduler.scheduled.count == CalendarEventStore.maximumScheduledReminders,
            "in-session adds are capped as well, not only a reload"
        )

        let scheduler = RecordingCalendarReminderScheduler()
        _ = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        #expect(scheduler.scheduled.count == CalendarEventStore.maximumScheduledReminders)
        #expect(scheduler.scheduled.first?.title == "事件 0", "the nearest reminders are kept")
    }

    @Test
    func backupIncludesCalendarEvents() throws {
        let (source, sourceName) = makeDefaults()
        let (target, targetName) = makeDefaults()
        defer {
            source.removePersistentDomain(forName: sourceName)
            target.removePersistentDomain(forName: targetName)
        }
        let now = makeDate(2026, 6, 1, 12, 0)
        let store = CalendarEventStore(
            defaults: source,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: source),
            now: { now }
        )
        store.addEvent(
            title: "评审",
            date: makeDate(2026, 6, 2, 14, 0),
            reminderLead: .oneHour
        )

        let data = try SettingsBackup.export(
            defaults: source,
            stateDirectory: testStorageDirectory(for: source)
        )
        try SettingsBackup.restore(
            data,
            defaults: target,
            stateDirectory: testStorageDirectory(for: target)
        )

        let restored = CalendarEventStore(
            defaults: target,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: target),
            now: { now }
        )
        #expect(restored.events.map(\.title) == ["评审"])
        #expect(restored.events.first?.reminderLead == .oneHour)
    }

    @Test
    func eventTimeHelpersComposeTheSelectedDay() throws {
        let selectedDay = makeDate(2026, 2, 17, 0, 0)
        let pickedTime = makeDate(2026, 2, 17, 9, 30)

        #expect(
            LumaCalendarData.combining(day: selectedDay, time: pickedTime)
                == makeDate(2026, 2, 17, 9, 30),
            "the time picker keeps its hour and minute on the selected day"
        )
        #expect(
            LumaCalendarData.defaultEventTime(for: selectedDay, now: makeDate(2026, 2, 17, 12, 20))
                == makeDate(2026, 2, 17, 13, 0),
            "today defaults to the next full hour"
        )
        #expect(
            LumaCalendarData.defaultEventTime(for: makeDate(2026, 3, 1, 0, 0), now: makeDate(2026, 2, 17, 12, 20))
                == makeDate(2026, 3, 1, 9, 0),
            "other days default to 9:00"
        )
        #expect(
            LumaCalendarData.defaultEventTime(for: selectedDay, now: makeDate(2026, 2, 17, 23, 30))
                == makeDate(2026, 2, 17, 23, 59),
            "late at night the default stays in the future on the selected day"
        )
        #expect(!LumaCalendarData.shortDateTimeText(for: pickedTime).isEmpty)
    }

    @Test
    func notificationIdentifiersRoundTrip() throws {
        let id = UUID()
        let identifier = SystemCalendarReminderScheduler.identifier(for: id)
        #expect(SystemCalendarReminderScheduler.eventID(from: identifier) == id)
        #expect(SystemCalendarReminderScheduler.eventID(from: "other.notification") == nil)
        #expect(
            SystemCalendarReminderScheduler.eventID(
                from: SystemCalendarReminderScheduler.identifierPrefix + "not-a-uuid"
            ) == nil
        )
    }

    @Test
    func unknownReminderValuesDecodeAsNoReminder() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let payload: [[String: Any]] = [[
            "id": UUID().uuidString,
            "title": "未来版本写入的事件",
            "date": makeDate(2026, 6, 2, 14, 0).timeIntervalSinceReferenceDate,
            "reminderLead": 999,
            "createdAt": now.timeIntervalSinceReferenceDate
        ]]
        let data = try JSONSerialization.data(withJSONObject: payload)
        defaults.set(data, forKey: CalendarEventStore.storageKey)

        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        #expect(store.events.count == 1, "an unknown lead must not discard the event")
        #expect(store.events.first?.title == "未来版本写入的事件")
        #expect(store.events.first?.reminderLead == nil)
    }

    @Test
    func corruptPayloadKeepsReadableEvents() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let now = makeDate(2026, 6, 1, 12, 0)
        let good: [String: Any] = [
            "id": UUID().uuidString,
            "title": "可读事件",
            "date": makeDate(2026, 6, 2, 14, 0).timeIntervalSinceReferenceDate,
            "createdAt": now.timeIntervalSinceReferenceDate
        ]
        let bad: [String: Any] = ["id": "not-a-uuid", "title": 42]
        let data = try JSONSerialization.data(withJSONObject: [good, bad])
        defaults.set(data, forKey: CalendarEventStore.storageKey)

        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults),
            now: { now }
        )
        #expect(store.events.map(\.title) == ["可读事件"], "one broken row must not wipe the calendar")
    }

    @Test
    func unreadablePayloadLeavesStoredDataAlone() throws {
        let (defaults, name) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let original = Data("not json".utf8)
        defaults.set(original, forKey: CalendarEventStore.storageKey)

        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: RecordingCalendarReminderScheduler(),
            storageDirectory: testStorageDirectory(for: defaults)
        )
        #expect(store.events.isEmpty)
        #expect(defaults.data(forKey: CalendarEventStore.storageKey) == original)
    }

    private func makeDefaults() -> (UserDefaults, String) {
        let name = "app.luma.tests.calendar." + UUID().uuidString
        let defaults = UserDefaults(suiteName: name)!
        defaults.removePersistentDomain(forName: name)
        return (defaults, name)
    }

    private func makeDate(_ year: Int, _ month: Int, _ day: Int, _ hour: Int, _ minute: Int) -> Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        return calendar.date(from: DateComponents(
            year: year,
            month: month,
            day: day,
            hour: hour,
            minute: minute
        ))!
    }
}

private final class RecordingCalendarReminderScheduler: CalendarReminderScheduling {
    var scheduled: [CalendarScheduledReminder] = []
    var canceledEventIDs: [UUID] = []
    var cancelAllCount = 0
    var status: CalendarNotificationStatus = .authorized
    var authorizationResult: CalendarNotificationStatus = .authorized
    var authorizationRequests = 0

    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        completion(status)
    }

    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        authorizationRequests += 1
        status = authorizationResult
        completion(authorizationResult)
    }

    func schedule(_ reminder: CalendarScheduledReminder) {
        scheduled.append(reminder)
    }

    func cancel(eventIDs: [UUID]) {
        canceledEventIDs.append(contentsOf: eventIDs)
        scheduled.removeAll { eventIDs.contains($0.eventID) }
    }

    func cancelAll() {
        cancelAllCount += 1
        scheduled.removeAll()
    }
}


/// Tests keep each calendar store in a unique temp directory keyed by the UserDefaults instance.
private final class CalendarTestStorageRegistry {
    static let shared = CalendarTestStorageRegistry()
    private let lock = NSLock()
    // Keep a strong reference to each UserDefaults instance so its ObjectIdentifier
    // cannot be reused by a later test after deallocation.
    private var entries: [ObjectIdentifier: (defaults: UserDefaults, url: URL)] = [:]

    func directory(for defaults: UserDefaults) -> URL {
        let key = ObjectIdentifier(defaults)
        lock.lock()
        defer { lock.unlock() }
        if let existing = entries[key]?.url { return existing }
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("LumaCalendarTests-" + UUID().uuidString, isDirectory: true)
        entries[key] = (defaults, url)
        return url
    }
}

private func testStorageDirectory(for defaults: UserDefaults) -> URL {
    CalendarTestStorageRegistry.shared.directory(for: defaults)
}
