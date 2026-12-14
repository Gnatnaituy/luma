import AppKit
import ApplicationServices
import Combine
import Foundation
import ServiceManagement

struct IndexedFile: Equatable, Identifiable {
    let url: URL
    let name: String
    var id: String { url.path }
}

@MainActor
final class FileSearchIndex: ObservableObject {
    @Published private(set) var results: [IndexedFile] = []
    private var query: NSMetadataQuery?
    private var observer: NSObjectProtocol?
    private var pendingSearch: DispatchWorkItem?
    private var generation = 0
    private var cache: [String: [IndexedFile]] = [:]
    private var cacheOrder: [String] = []
    private let cacheLimit = 24
    private let debounceDelay: TimeInterval

    init(debounceDelay: TimeInterval = 0.2) {
        self.debounceDelay = debounceDelay
    }

    func search(_ text: String) {
        let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
        pendingSearch?.cancel()
        pendingSearch = nil
        guard value.count >= 2 else {
            stop()
            generation += 1
            results = []
            return
        }
        let key = value.lowercased()
        if let cached = cache[key] {
            stop()
            generation += 1
            results = cached
            return
        }
        let work = DispatchWorkItem { [weak self] in
            Task { @MainActor in
                self?.startQuery(for: value, cacheKey: key)
            }
        }
        pendingSearch = work
        DispatchQueue.main.asyncAfter(deadline: .now() + debounceDelay, execute: work)
    }

    private func startQuery(for value: String, cacheKey: String) {
        stop()
        generation += 1
        let currentGeneration = generation
        let metadataQuery = NSMetadataQuery()
        metadataQuery.searchScopes = [NSMetadataQueryLocalComputerScope]
        let namePredicate = NSPredicate(format: "%K CONTAINS[cd] %@", NSMetadataItemFSNameKey, value)
        let pathPredicate = NSPredicate(format: "%K CONTAINS[cd] %@", NSMetadataItemPathKey, value)
        metadataQuery.predicate = NSCompoundPredicate(orPredicateWithSubpredicates: [namePredicate, pathPredicate])
        observer = NotificationCenter.default.addObserver(
            forName: .NSMetadataQueryDidFinishGathering,
            object: metadataQuery,
            queue: .main
        ) { [weak self] notification in
            Task { @MainActor in
                guard let self,
                      self.generation == currentGeneration,
                      let finishedQuery = notification.object as? NSMetadataQuery,
                      finishedQuery === self.query else { return }
                finishedQuery.disableUpdates()
                let files = finishedQuery.results.compactMap { result -> IndexedFile? in
                    guard let item = result as? NSMetadataItem,
                          let path = item.value(forAttribute: NSMetadataItemPathKey) as? String,
                          !URL(fileURLWithPath: path).lastPathComponent.hasPrefix(".") else { return nil }
                    let url = URL(fileURLWithPath: path)
                    return IndexedFile(url: url, name: url.lastPathComponent)
                }
                self.stop()
                let ranked = Self.rank(files, query: value)
                self.storeCache(ranked, for: cacheKey)
                self.results = ranked
                if files.isEmpty {
                    self.startFallback(for: value, cacheKey: cacheKey, generation: currentGeneration)
                }
            }
        }
        query = metadataQuery
        metadataQuery.start()
    }

    private func startFallback(for value: String, cacheKey: String, generation currentGeneration: Int) {
        let roots = Self.defaultFallbackRoots
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let matches = Self.fallbackMatches(query: value, roots: roots)
            DispatchQueue.main.async {
                guard let self, self.generation == currentGeneration else { return }
                self.storeCache(matches, for: cacheKey)
                self.results = matches
            }
        }
    }

    nonisolated private static var defaultFallbackRoots: [URL] {
        let home = FileManager.default.homeDirectoryForCurrentUser
        return ["Documents", "Desktop", "Downloads"].map {
            home.appendingPathComponent($0, isDirectory: true)
        }
    }

    nonisolated static func rank(_ files: [IndexedFile], query: String, limit: Int = 12) -> [IndexedFile] {
        let scored = files.compactMap { file -> (IndexedFile, Int)? in
            guard let score = SearchMatcher.score(
                query: query,
                title: file.name,
                keywords: [file.url.deletingLastPathComponent().path]
            ) else { return nil }
            return (file, score)
        }
        .sorted { lhs, rhs in
            lhs.1 == rhs.1
                ? lhs.0.name.localizedStandardCompare(rhs.0.name) == .orderedAscending
                : lhs.1 > rhs.1
        }
        return Array(scored.prefix(limit).map(\.0))
    }

    /// Spotlight-free fallback used when the metadata index returns nothing
    /// (Spotlight disabled, external volume, freshly created folder).
    nonisolated static func fallbackMatches(query: String, roots: [URL], limit: Int = 12) -> [IndexedFile] {
        let fileManager = FileManager.default
        var found: [(IndexedFile, Int)] = []
        var visited = 0
        let maximumVisited = 50_000
        for root in roots where visited < maximumVisited {
            guard fileManager.fileExists(atPath: root.path),
                  let enumerator = fileManager.enumerator(
                      at: root,
                      includingPropertiesForKeys: [.isRegularFileKey],
                      options: [.skipsHiddenFiles, .skipsPackageDescendants]
                  ) else { continue }
            for case let url as URL in enumerator {
                visited += 1
                if visited >= maximumVisited { break }
                guard (try? url.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true else { continue }
                let name = url.lastPathComponent
                guard let score = SearchMatcher.score(
                    query: query,
                    title: name,
                    keywords: [url.deletingLastPathComponent().path]
                ) else { continue }
                found.append((IndexedFile(url: url, name: name), score))
            }
        }
        found.sort { lhs, rhs in
            lhs.1 == rhs.1
                ? lhs.0.name.localizedStandardCompare(rhs.0.name) == .orderedAscending
                : lhs.1 > rhs.1
        }
        return Array(found.prefix(limit).map(\.0))
    }

    private func storeCache(_ files: [IndexedFile], for key: String) {
        cache[key] = files
        cacheOrder.removeAll { $0 == key }
        cacheOrder.append(key)
        while cacheOrder.count > cacheLimit {
            let oldest = cacheOrder.removeFirst()
            cache[oldest] = nil
        }
    }

    private func stop() {
        query?.stop()
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        query = nil
    }

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
    }
}

enum SelectedTextReader {
    static func read() -> String {
        let system = AXUIElementCreateSystemWide()
        var focused: CFTypeRef?
        guard AXUIElementCopyAttributeValue(system, kAXFocusedUIElementAttribute as CFString, &focused) == .success,
              let element = focused as! AXUIElement?,
              AXUIElementCopyAttributeValue(element, kAXSelectedTextAttribute as CFString, &focused) == .success
        else { return "" }
        return focused as? String ?? ""
    }
}


enum LoginItemManager {
    static var isEnabled: Bool { SMAppService.mainApp.status == .enabled }
    static func setEnabled(_ enabled: Bool) throws {
        if enabled { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
    }
}

struct LumaBackup: Codable {
    let version: Int
    let exportedAt: Date
    let values: [String: String]
    /// 带版本 JSON 状态文件的原始 payload（key = 文件名，value = base64）。
    let files: [String: String]?
}

enum SettingsBackup {
    static let supportedKeys = [
        "Luma.showsStatusBarIcon", "Luma.recentSearchDisplayMode", "Luma.panelTransparency",
        AppLanguage.storageKey,
        "Luma.globalShortcut", "Luma.keywordShortcuts", "Luma.pluginConfigurations",
        "Luma.recentUsage.v1",
        "luma.stock.query-records.v1", "luma.stock.color-theme.v1", "luma.stock.data-source.v1",
        "luma.weather.locations.v1", "luma.weather.data-source.v1",
        CalendarEventStore.storageKey,
        "luma.clipboard.retention.v1", "luma.clipboard.storage-limit.v1",
        "luma.clipboard.image-preview-size.v1",
        "luma.twofactor.accounts.v1", "luma.twofactor.auto-dismiss.v1", "luma.twofactor.highlight-expiring.v1",
        "luma.twofactor.hides-codes.v1",
        "luma.ai.providers.v1", "luma.ai.selected-provider.v1",
        "luma.translation.backend.v1", "luma.translation.provider.v1", "luma.translation.model.v1",
        // 局域网同步：只带走开关状态，配对密钥与设备表在钥匙串里、从不导出。
        "luma.sync.enabled.v1", "luma.sync.twofactor-secrets.v1",
        // 文件传输：同样只带走接收开关；记录与端点缓存不导出。
        "luma.transfer.receive-enabled.v1"
    ]

    static let stateFileNames = [CalendarEventStore.fileName, RecentUsageStore.fileName]

    static func export(
        defaults: UserDefaults = .standard,
        stateDirectory: URL = LocalStateDirectory.defaultURL
    ) throws -> Data {
        var values: [String: String] = [:]
        for key in supportedKeys {
            guard let value = defaults.object(forKey: key) else { continue }
            if let data = value as? Data { values[key] = data.base64EncodedString() }
            else if let text = value as? String { values[key] = "text:\(text)" }
            else if let bool = value as? Bool { values[key] = "bool:\(bool)" }
            else if let number = value as? NSNumber { values[key] = "number:\(number.stringValue)" }
        }
        var files: [String: String] = [:]
        for fileName in stateFileNames {
            let file = VersionedJSONFile(fileName: fileName, directory: stateDirectory)
            if let payload = file.load().payloadData {
                files[fileName] = payload.base64EncodedString()
            }
        }
        return try JSONEncoder().encode(LumaBackup(
            version: 1,
            exportedAt: Date(),
            values: values,
            files: files.isEmpty ? nil : files
        ))
    }

    static func restore(
        _ data: Data,
        defaults: UserDefaults = .standard,
        stateDirectory: URL = LocalStateDirectory.defaultURL
    ) throws {
        let backup = try JSONDecoder().decode(LumaBackup.self, from: data)
        guard backup.version == 1 else { return }
        for (key, value) in backup.values where supportedKeys.contains(key) {
            if value.hasPrefix("text:") { defaults.set(String(value.dropFirst(5)), forKey: key) }
            else if value.hasPrefix("bool:") { defaults.set(String(value.dropFirst(5)) == "true", forKey: key) }
            else if value.hasPrefix("number:") {
                let text = String(value.dropFirst(7))
                if let number = Int(text) { defaults.set(number, forKey: key) }
                else if let number = Double(text) { defaults.set(number, forKey: key) }
            }
            else if let data = Data(base64Encoded: value) { defaults.set(data, forKey: key) }
        }
        for (fileName, base64) in backup.files ?? [:] where stateFileNames.contains(fileName) {
            guard let payload = Data(base64Encoded: base64) else { continue }
            try VersionedJSONFile(fileName: fileName, directory: stateDirectory).savePayload(payload)
        }
        // 旧版备份把日历与最近使用留在 UserDefaults 里：还原时迁移到带版本的 JSON 文件。
        let legacyStateKeys = [
            CalendarEventStore.storageKey: CalendarEventStore.fileName,
            RecentUsageStore.storageKey: RecentUsageStore.fileName
        ]
        for (defaultsKey, fileName) in legacyStateKeys where backup.files?[fileName] == nil {
            guard let legacy = defaults.data(forKey: defaultsKey) else { continue }
            try VersionedJSONFile(fileName: fileName, directory: stateDirectory).savePayload(legacy)
        }
    }
}
