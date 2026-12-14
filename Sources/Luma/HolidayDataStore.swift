import Combine
import Foundation

/// Statutory holiday / make-up workday data.
///
/// The schedule is bundled as `Resources/holidays.json`; users can update it over
/// the network into `~/Library/Application Support/Luma/holidays.json`, which
/// overrides the bundled copy. A built-in fallback keeps the calendar usable if
/// neither file is present.
final class HolidayDataStore: ObservableObject {
    static let shared = HolidayDataStore()
    static let remoteURL = URL(string: "https://raw.githubusercontent.com/Gnatnaituy/luma/main/Resources/holidays.json")
    static let file_name = "holidays.json"

    struct FileDocument: Decodable {
        struct Entry: Decodable {
            let date: String
            let name: String
            let kind: String
        }
        let version: Int
        let entries: [Entry]
    }

    @Published private(set) var schedule: [String: LumaCalendarHoliday]
    @Published private(set) var isUpdating = false
    @Published private(set) var lastUpdateMessage = ""

    private let overrideURL: URL

    init(overrideDirectory: URL = LocalStateDirectory.defaultURL) {
        overrideURL = overrideDirectory.appendingPathComponent(Self.file_name, isDirectory: false)
        schedule = Self.loadSchedule(overrideURL: overrideURL)
    }

    static func parse(_ data: Data) -> [String: LumaCalendarHoliday]? {
        guard let document = try? JSONDecoder().decode(FileDocument.self, from: data),
              document.version <= 1,
              !document.entries.isEmpty else { return nil }
        var result: [String: LumaCalendarHoliday] = [:]
        for entry in document.entries {
            let kind: LumaCalendarHolidayKind?
            switch entry.kind {
            case "holiday": kind = .holiday
            case "workday": kind = .workday
            default: kind = nil
            }
            guard let kind, isDateKey(entry.date), !entry.name.isEmpty else { return nil }
            result[entry.date] = LumaCalendarHoliday(name: entry.name, kind: kind)
        }
        return result
    }

    static func loadSchedule(overrideURL: URL) -> [String: LumaCalendarHoliday] {
        if let data = try? Data(contentsOf: overrideURL),
           let parsed = parse(data) {
            return parsed
        }
        if let bundledURL = Bundle.main.url(forResource: "holidays", withExtension: "json"),
           let data = try? Data(contentsOf: bundledURL),
           let parsed = parse(data) {
            return parsed
        }
        return LumaCalendarData.fallbackHolidaySchedule
    }

    private static func isDateKey(_ value: String) -> Bool {
        let parts = value.split(separator: "-")
        guard parts.count == 3,
              parts[0].count == 4,
              parts[1].count == 2,
              parts[2].count == 2 else { return false }
        return parts.allSatisfy { $0.allSatisfy(\.isNumber) }
    }

    func updateFromNetwork() {
        guard !isUpdating, let url = Self.remoteURL else { return }
        isUpdating = true
        lastUpdateMessage = ""
        var request = URLRequest(url: url)
        request.timeoutInterval = 15
        request.setValue("Luma", forHTTPHeaderField: "User-Agent")
        Task { @MainActor [weak self] in
            do {
                let (data, response) = try await URLSession.shared.data(for: request)
                guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
                    throw URLError(.badServerResponse)
                }
                guard let parsed = Self.parse(data) else {
                    throw URLError(.cannotParseResponse)
                }
                try self?.saveOverride(data)
                guard let self else { return }
                self.schedule = parsed
                self.isUpdating = false
                self.lastUpdateMessage = L10n.text("节假日数据已更新", "Holiday data updated")
            } catch {
                guard let self else { return }
                self.isUpdating = false
                self.lastUpdateMessage = L10n.text(
                    "更新失败：\(error.localizedDescription)",
                    "Update failed: \(error.localizedDescription)"
                )
            }
        }
    }

    private func saveOverride(_ data: Data) throws {
        let fileManager = FileManager.default
        let directory = overrideURL.deletingLastPathComponent()
        try fileManager.createDirectory(
            at: directory,
            withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700]
        )
        try data.write(to: overrideURL, options: .atomic)
        try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: overrideURL.path)
    }
}
