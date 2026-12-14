import Combine
import Foundation

enum RecentUsageKind: String, Codable {
    case plugin
    case application
}

struct RecentUsageItem: Codable, Equatable, Identifiable {
    let kind: RecentUsageKind
    let pluginIdentifier: String?
    let applicationURL: URL?
    let title: String
    let subtitle: String
    var lastUsedAt: Date
    var useCount: Int

    init(
        kind: RecentUsageKind,
        pluginIdentifier: String?,
        applicationURL: URL?,
        title: String,
        subtitle: String,
        lastUsedAt: Date = Date(),
        useCount: Int = 1
    ) {
        self.kind = kind
        self.pluginIdentifier = pluginIdentifier
        self.applicationURL = applicationURL
        self.title = title
        self.subtitle = subtitle
        self.lastUsedAt = lastUsedAt
        self.useCount = useCount
    }

    private enum CodingKeys: String, CodingKey {
        case kind, pluginIdentifier, applicationURL, title, subtitle, lastUsedAt, useCount
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        kind = try container.decode(RecentUsageKind.self, forKey: .kind)
        pluginIdentifier = try container.decodeIfPresent(String.self, forKey: .pluginIdentifier)
        applicationURL = try container.decodeIfPresent(URL.self, forKey: .applicationURL)
        title = try container.decode(String.self, forKey: .title)
        subtitle = try container.decode(String.self, forKey: .subtitle)
        lastUsedAt = try container.decodeIfPresent(Date.self, forKey: .lastUsedAt) ?? .distantPast
        useCount = try container.decodeIfPresent(Int.self, forKey: .useCount) ?? 1
    }

    var id: String {
        switch kind {
        case .plugin:
            "plugin:\(pluginIdentifier ?? title)"
        case .application:
            "application:\(applicationURL?.standardizedFileURL.path ?? title)"
        }
    }

    var plugin: Plugin? {
        guard let pluginIdentifier else { return nil }
        return Plugin(rawValue: pluginIdentifier)
    }

    var application: InstalledApplication? {
        guard let applicationURL else { return nil }
        return InstalledApplication(
            url: applicationURL,
            name: title,
            bundleIdentifier: ["macOS 应用程序", "macOS Application"].contains(subtitle) ? nil : subtitle
        )
    }

    static func plugin(_ plugin: Plugin) -> RecentUsageItem {
        RecentUsageItem(
            kind: .plugin,
            pluginIdentifier: plugin.rawValue,
            applicationURL: nil,
            title: plugin.title,
            subtitle: plugin.subtitle
        )
    }

    static func application(_ application: InstalledApplication) -> RecentUsageItem {
        RecentUsageItem(
            kind: .application,
            pluginIdentifier: nil,
            applicationURL: application.url,
            title: application.name,
            subtitle: application.bundleIdentifier ?? L10n.text("macOS 应用程序", "macOS Application")
        )
    }
}

final class RecentUsageStore: ObservableObject {
    static let storageKey = "Luma.recentUsage.v1"
    static let fileName = "recent-usage.json"

    @Published private(set) var items: [RecentUsageItem]

    private let defaults: UserDefaults
    private let file: VersionedJSONFile
    private let now: () -> Date
    private let maximumItemCountPerKind = 15

    init(
        defaults: UserDefaults = .standard,
        storageDirectory: URL = LocalStateDirectory.defaultURL,
        now: @escaping () -> Date = Date.init
    ) {
        self.defaults = defaults
        self.file = VersionedJSONFile(fileName: Self.fileName, directory: storageDirectory)
        self.now = now
        switch file.load() {
        case .payload(let data):
            items = (try? JSONDecoder().decode([RecentUsageItem].self, from: data)) ?? []
        case .missing:
            if let legacy = defaults.data(forKey: Self.storageKey),
               let decoded = try? JSONDecoder().decode([RecentUsageItem].self, from: legacy) {
                items = decoded
                persist()
            } else {
                items = []
            }
        case .unreadable, .unsupported:
            items = []
        }
    }

    /// 频率 + 最近时间的综合加权（frecency），用于搜索排序的加分项。
    func frecencyBonus(for itemID: String, now currentDate: Date? = nil) -> Int {
        guard let item = items.first(where: { $0.id == itemID }) else { return 0 }
        let age = (currentDate ?? now()).timeIntervalSince(item.lastUsedAt)
        let recencyBonus: Int
        switch age {
        case ..<86_400: recencyBonus = 60
        case ..<(7 * 86_400): recencyBonus = 40
        case ..<(30 * 86_400): recencyBonus = 20
        default: recencyBonus = 5
        }
        return min(max(item.useCount, 1), 10) * 10 + recencyBonus
    }

    func record(plugin: Plugin) {
        record(.plugin(plugin))
    }

    func record(application: InstalledApplication) {
        record(.application(application))
    }

    private func record(_ item: RecentUsageItem) {
        var updated = items.filter { $0.id != item.id }
        var recorded = item
        recorded.lastUsedAt = now()
        recorded.useCount = (items.first(where: { $0.id == item.id })?.useCount ?? 0) + 1
        updated.insert(recorded, at: 0)
        var counts: [RecentUsageKind: Int] = [:]
        items = updated.filter { candidate in
            let count = counts[candidate.kind, default: 0]
            guard count < maximumItemCountPerKind else { return false }
            counts[candidate.kind] = count + 1
            return true
        }
        persist()
    }

    private func persist() {
        guard let data = try? JSONEncoder().encode(items) else { return }
        do {
            try file.savePayload(data)
        } catch {
            NSLog("Luma recent usage persistence failed: %@", error.localizedDescription)
        }
    }
}
