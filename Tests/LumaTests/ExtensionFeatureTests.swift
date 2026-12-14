import Foundation
import Testing

@testable import Luma

private func extensionTempDirectory(_ name: String) -> URL {
    let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("LumaExtTests-" + name + "-" + UUID().uuidString, isDirectory: true)
    try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

private func extensionDefaults() -> (UserDefaults, String) {
    let suite = "app.luma.extension-tests." + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defaults.removePersistentDomain(forName: suite)
    return (defaults, suite)
}

private func extensionDate(_ year: Int, _ month: Int, _ day: Int, _ hour: Int = 9, _ minute: Int = 0) -> Date {
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = .current
    return calendar.date(from: DateComponents(
        year: year, month: month, day: day, hour: hour, minute: minute
    ))!
}

private final class ExtensionReminderScheduler: CalendarReminderScheduling {
    var scheduled: [CalendarScheduledReminder] = []
    var status: CalendarNotificationStatus = .authorized
    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void) { completion(status) }
    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void) { completion(status) }
    func schedule(_ reminder: CalendarScheduledReminder) { scheduled.append(reminder) }
    func cancel(eventIDs: [UUID]) { scheduled.removeAll { eventIDs.contains($0.eventID) } }
    func cancelAll() { scheduled.removeAll() }
}

@Suite
struct SearchExperienceTests {
    @Test
    func pinyinInitialsAndFullPinyinMatch() {
        #expect(SearchMatcher.score(query: "zd", title: "终端") != nil)
        #expect(SearchMatcher.score(query: "zhongduan", title: "终端") != nil)
        #expect(SearchMatcher.score(query: "weixin", title: "微信") != nil)
        #expect(SearchMatcher.score(query: "wx", title: "微信") != nil)
        #expect(SearchMatcher.score(query: "xyz", title: "终端") == nil)
    }

    @Test
    func fuzzySubsequenceAndTypoMatch() {
        #expect(SearchMatcher.score(query: "vsc", title: "Visual Studio Code") != nil)
        #expect(SearchMatcher.score(query: "termnal", title: "Terminal") != nil)
        #expect(SearchMatcher.score(query: "json", title: "Encoding Tools", keywords: ["json"]) != nil)
        #expect(SearchMatcher.score(query: "code vis", title: "Visual Studio Code") != nil)
    }

    @Test
    func recentUsageFrecencyBonusPrefersRecentlyUsed() {
        let (defaults, suite) = extensionDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = extensionTempDirectory("frecency")
        let now = extensionDate(2026, 6, 1, 12)
        let store = RecentUsageStore(defaults: defaults, storageDirectory: directory, now: { now })
        store.record(application: InstalledApplication(
            url: URL(fileURLWithPath: "/Applications/Safari.app"),
            name: "Safari",
            bundleIdentifier: "com.apple.Safari"
        ))
        #expect(store.frecencyBonus(for: "application:/Applications/Safari.app", now: now) > 0)
        #expect(store.frecencyBonus(for: "application:/Applications/Unknown.app", now: now) == 0)
    }

    @Test
    func installedAppSearchSupportsPinyinAndFuzzy() {
        let apps = [
            InstalledApplication(url: URL(fileURLWithPath: "/Applications/Terminal.app"), name: "Terminal", bundleIdentifier: "com.apple.Terminal"),
            InstalledApplication(url: URL(fileURLWithPath: "/Applications/ZhongDuan.app"), name: "终端", bundleIdentifier: "app.luma.zhongduan")
        ]
        let index = InstalledAppIndex(applications: apps)
        #expect(index.search("zd").map(\.name) == ["终端"])
        #expect(index.search("termnal").map(\.name) == ["Terminal"])
    }

    @Test
    @MainActor
    func fileSearchFallbackFindsFilesByNameAndPath() throws {
        let root = extensionTempDirectory("files")
        let nested = root.appendingPathComponent("Reports", isDirectory: true)
        try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)
        let invoice = nested.appendingPathComponent("invoice-2026.pdf")
        try Data("x".utf8).write(to: invoice)
        let notes = root.appendingPathComponent("notes.txt")
        try Data("x".utf8).write(to: notes)
        let matches = FileSearchIndex.fallbackMatches(query: "invoice", roots: [root])
        #expect(matches.map(\.url.lastPathComponent) == ["invoice-2026.pdf"])
        let pathMatches = FileSearchIndex.fallbackMatches(query: "reports", roots: [root])
        #expect(pathMatches.map(\.url.lastPathComponent).contains("invoice-2026.pdf"))
    }

    @Test
    @MainActor
    func launcherModelRanksRecentAppByFrecency() throws {
        let (defaults, suite) = extensionDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let now = extensionDate(2026, 6, 1, 12)
        let directory = extensionTempDirectory("ranking")
        let recentUsage = RecentUsageStore(defaults: defaults, storageDirectory: directory, now: { now })
        let apps = [
            InstalledApplication(url: URL(fileURLWithPath: "/Applications/Safari.app"), name: "Safari", bundleIdentifier: "com.apple.Safari"),
            InstalledApplication(url: URL(fileURLWithPath: "/Applications/Safari Technology Preview.app"), name: "Safari Technology Preview", bundleIdentifier: "com.apple.SafariTechnologyPreview")
        ]
        recentUsage.record(application: apps[1])
        let pluginSettings = PluginSettings(defaults: defaults)
        let model = LauncherModel(
            clipboard: ClipboardMonitor(entries: []),
            pluginSettings: pluginSettings,
            installedApps: InstalledAppIndex(applications: apps),
            recentUsage: recentUsage,
            fileSearch: FileSearchIndex()
        )
        model.query = "safari"
        #expect(model.filteredApplications.first?.name == "Safari Technology Preview")
    }

    @Test
    func recentUsageMigratesLegacyDefaultsAndWritesVersionedFile() throws {
        let (defaults, suite) = extensionDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = extensionTempDirectory("migration")
        let legacyItem = RecentUsageItem(
            kind: .application,
            pluginIdentifier: nil,
            applicationURL: URL(fileURLWithPath: "/Applications/Mail.app"),
            title: "Mail",
            subtitle: "com.apple.mail"
        )
        defaults.set(try JSONEncoder().encode([legacyItem]), forKey: RecentUsageStore.storageKey)
        let store = RecentUsageStore(defaults: defaults, storageDirectory: directory)
        #expect(store.items.map(\.title) == ["Mail"])
        let file = VersionedJSONFile(fileName: RecentUsageStore.fileName, directory: directory)
        let result = file.load()
        #expect(result.payloadData != nil)

        let freshDefaults = UserDefaults(suiteName: "app.luma.extension-tests.fresh." + UUID().uuidString)!
        let reloaded = RecentUsageStore(defaults: freshDefaults, storageDirectory: directory)
        #expect(reloaded.items.map(\.title) == ["Mail"])
    }
}

@Suite
struct CalendarFeatureTests {
    @Test
    func recurrenceExpandsOnMatchingDays() {
        let anchor = extensionDate(2026, 1, 5, 10)
        let daily = LumaCalendarEvent(
            id: UUID(), title: "Daily", date: anchor, reminderLead: nil,
            createdAt: anchor, recurrence: .daily
        )
        #expect(daily.occurs(on: extensionDate(2026, 1, 6, 0)))
        #expect(!daily.occurs(on: extensionDate(2026, 1, 4, 23)))
        let weekly = LumaCalendarEvent(
            id: UUID(), title: "Weekly", date: anchor, reminderLead: nil,
            createdAt: anchor, recurrence: .weekly
        )
        #expect(weekly.occurs(on: extensionDate(2026, 1, 12, 0)))
        #expect(!weekly.occurs(on: extensionDate(2026, 1, 13, 0)))

        let monthly = LumaCalendarEvent(
            id: UUID(), title: "Monthly", date: extensionDate(2026, 1, 31, 9),
            reminderLead: nil, createdAt: anchor, recurrence: .monthly
        )
        #expect(monthly.occurs(on: extensionDate(2026, 3, 31, 0)))
        #expect(!monthly.occurs(on: extensionDate(2026, 2, 28, 0)))

        let yearly = LumaCalendarEvent(
            id: UUID(), title: "Yearly", date: extensionDate(2026, 2, 28, 9),
            reminderLead: nil, createdAt: anchor, recurrence: .yearly
        )
        #expect(yearly.occurs(on: extensionDate(2027, 2, 28, 0)))
        #expect(!yearly.occurs(on: extensionDate(2027, 2, 27, 0)))
    }

    @Test
    func storeExpandsRecurringEventsAndSchedulesMultipleReminders() throws {
        let (defaults, suite) = extensionDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = extensionTempDirectory("calendar")
        let now = extensionDate(2026, 6, 1, 8)
        let scheduler = ExtensionReminderScheduler()
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: scheduler,
            storageDirectory: directory,
            now: { now }
        )
        let event = try #require(store.addEvent(
            title: "站会",
            date: extensionDate(2026, 6, 2, 9),
            reminderLead: .atTime,
            recurrence: .daily
        ))
        #expect(store.events(on: extensionDate(2026, 6, 4, 0)).map(\.id) == [event.id])
        #expect(scheduler.scheduled.count > 1)
        #expect(scheduler.scheduled.allSatisfy { $0.eventID == event.id })
        #expect(Set(scheduler.scheduled.map(\.occurrence)).count == scheduler.scheduled.count)
        #expect(CalendarRecurrence.casesContains(event.recurrence))
    }

    @Test
    func icsRoundTripKeepsRecurrenceAndReminder() throws {
        let date = extensionDate(2026, 6, 1, 14, 30)
        let event = LumaCalendarEvent(
            id: UUID(), title: "评审, 带逗号\\斜杠",
            date: date, reminderLead: .fifteenMinutes,
            createdAt: extensionDate(2026, 5, 1), recurrence: .weekly
        )
        let ics = CalendarICS.export(events: [event])
        #expect(ics.contains("RRULE:FREQ=WEEKLY"))
        #expect(ics.contains("TRIGGER:-PT15M"))
        let imported = CalendarICS.importEvents(from: ics)
        #expect(imported.count == 1)
        let first = try #require(imported.first)
        #expect(first.id == event.id)
        #expect(first.title == event.title)
        #expect(first.recurrence == .weekly)
        #expect(first.reminderLead == .fifteenMinutes)
        #expect(abs(first.date.timeIntervalSince(event.date)) < 1)
    }

    @Test
    func storeImportsIcsAndUpsertsByUID() throws {
        let (defaults, suite) = extensionDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = extensionTempDirectory("ics")
        let now = extensionDate(2026, 6, 1, 8)
        let store = CalendarEventStore(
            defaults: defaults,
            scheduler: ExtensionReminderScheduler(),
            storageDirectory: directory,
            now: { now }
        )
        let id = UUID()
        let ics = """
        BEGIN:VCALENDAR
        BEGIN:VEVENT
        UID:\(id.uuidString.lowercased())
        DTSTART:20260602T090000Z
        SUMMARY:导入事件
        END:VEVENT
        END:VCALENDAR
        """
        #expect(store.importICS(ics) == 1)
        #expect(store.events.map(\.id) == [id])
        let updated = ics.replacingOccurrences(of: "导入事件", with: "更新事件")
        #expect(store.importICS(updated) == 1)
        #expect(store.events.count == 1)
        #expect(store.events.first?.title == "更新事件")
        #expect(store.importICS("not an ics file") == 0)
    }

    @Test
    func holidayDataParsesAndFallsBackToBuiltInSchedule() throws {
        let json = """
        {"version":1,"entries":[
          {"date":"2027-01-01","name":"元旦","kind":"holiday"},
          {"date":"2027-01-04","name":"调休","kind":"workday"}
        ]}
        """
        let parsed = try #require(HolidayDataStore.parse(Data(json.utf8)))
        #expect(parsed["2027-01-01"]?.kind == .holiday)
        #expect(parsed["2027-01-04"]?.kind == .workday)
        #expect(HolidayDataStore.parse(Data("{}".utf8)) == nil)

        let directory = extensionTempDirectory("holidays")
        let store = HolidayDataStore(overrideDirectory: directory)
        #expect(store.schedule["2025-01-01"] == LumaCalendarData.fallbackHolidaySchedule["2025-01-01"])
        try Data(json.utf8).write(to: directory.appendingPathComponent(HolidayDataStore.file_name))
        let overridden = HolidayDataStore(overrideDirectory: directory)
        #expect(overridden.schedule["2027-01-01"]?.name == "元旦")
    }

    @Test
    func syncPayloadRoundTripsRecurrence() {
        let event = LumaCalendarEvent(
            id: UUID(), title: "同步", date: extensionDate(2026, 6, 1),
            reminderLead: .fiveMinutes, createdAt: extensionDate(2026, 5, 1),
            recurrence: .yearly
        )
        let payload = SyncEngine.payload(for: event)
        let record = SyncRecord(
            id: event.id.uuidString.lowercased(),
            deviceId: "device",
            updatedAt: 100,
            deletedAt: nil,
            payload: payload
        )
        let decoded = SyncEngine.event(from: record)
        #expect(decoded?.recurrence == .yearly)
    }
}

private extension CalendarRecurrence {
    static func casesContains(_ value: CalendarRecurrence?) -> Bool {
        guard let value else { return false }
        return allCases.contains(value)
    }
}

@Suite
struct SystemIntegrationTests {
    @Test
    func lumaURLSchemeParsesCommands() throws {
        let translate = try #require(URL(string: "luma://translate?text=%E4%BD%A0%E5%A5%BD"))
        #expect(LumaURLCommand.parse(translate) == .translate(text: "你好"))
        let send = try #require(URL(string: "luma://send?text=hello"))
        #expect(LumaURLCommand.parse(send) == .send(text: "hello"))
        let plugin = try #require(URL(string: "luma://plugin?name=calendar"))
        #expect(LumaURLCommand.parse(plugin) == .openPlugin(.calendar))
        let invalid = try #require(URL(string: "luma://translate"))
        #expect(LumaURLCommand.parse(invalid) == nil)
        let other = try #require(URL(string: "https://example.com"))
        #expect(LumaURLCommand.parse(other) == nil)
    }

    @Test
    func shareInboxURLParsesAndConsumesStagedPayload() throws {
        let session = UUID().uuidString.lowercased()
        let url = try #require(URL(string: "luma://share?session=\(session)"))
        #expect(LumaURLCommand.parse(url) == .shareInbox(session: session))
        #expect(LumaURLCommand.parse(try #require(URL(string: "luma://share?session=bad"))) == nil)

        let root = extensionTempDirectory("share-inbox")
        let sessionDirectory = root.appendingPathComponent(session, isDirectory: true)
        let fileDirectory = sessionDirectory.appendingPathComponent("0", isDirectory: true)
        try FileManager.default.createDirectory(at: fileDirectory, withIntermediateDirectories: true)
        let fileURL = fileDirectory.appendingPathComponent("note.txt")
        try Data("hello".utf8).write(to: fileURL)

        let manifest = ShareInbox.Manifest(files: ["0/note.txt", "../escape.txt"], text: "  caption  ")
        try JSONEncoder().encode(manifest).write(
            to: sessionDirectory.appendingPathComponent("manifest.json")
        )
        let payload = try #require(ShareInbox.consume(session: session, directory: root))
        #expect(payload.files.map(\.lastPathComponent) == ["note.txt"])
        #expect(payload.text == "caption")

        ShareInbox.cleanup(session: session, directory: root)
        #expect(!FileManager.default.fileExists(atPath: sessionDirectory.path))
        #expect(ShareInbox.consume(session: "not-a-uuid", directory: root) == nil)
    }

    @Test
    func versionedFileReportsCorruptAndFutureDocuments() throws {
        let directory = extensionTempDirectory("versioned")
        let file = VersionedJSONFile(fileName: "state.json", directory: directory)
        #expect(file.load() == .missing)
        try Data("not json".utf8).write(to: file.url)
        #expect(file.load() == .unreadable)
        try Data("{\"version\":99,\"payload\":[]}".utf8).write(to: file.url)
        #expect(file.load() == .unsupported(version: 99))
        try file.savePayload(Data("[\"a\"]".utf8))
        #expect(file.load().payloadData != nil)
    }
}
