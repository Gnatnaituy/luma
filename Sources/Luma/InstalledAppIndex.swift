import AppKit
import Combine
import Foundation

struct InstalledApplication: Equatable, Identifiable {
    let url: URL
    let name: String
    let bundleIdentifier: String?

    var id: String { url.path }

    func matches(_ query: String) -> Bool {
        SearchMatcher.score(
            query: query,
            title: name,
            keywords: bundleIdentifier.map { [$0] } ?? []
        ) != nil
    }
}

final class InstalledAppIndex: ObservableObject {
    @Published private(set) var applications: [InstalledApplication]

    private let roots: [URL]
    private var hasStarted: Bool
    private var isScanning = false
    private var pendingRefresh = false
    private var lastScanDate: Date?
    private var workspaceObservers: [NSObjectProtocol] = []

    init(
        applications: [InstalledApplication]? = nil,
        roots: [URL] = InstalledAppIndex.standardRoots
    ) {
        self.roots = roots
        self.applications = applications ?? []
        hasStarted = applications != nil
        if applications != nil { lastScanDate = Date() }
    }

    deinit {
        for observer in workspaceObservers {
            NSWorkspace.shared.notificationCenter.removeObserver(observer)
        }
    }

    func start() {
        guard !hasStarted else { return }
        hasStarted = true
        refresh(force: true)
        let center = NSWorkspace.shared.notificationCenter
        let names: [Notification.Name] = [
            NSWorkspace.didLaunchApplicationNotification,
            NSWorkspace.didTerminateApplicationNotification
        ]
        for name in names {
            let observer = center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                self?.refresh(maxAge: 30)
            }
            workspaceObservers.append(observer)
        }
    }

    /// Rescan the application roots. Throttled so panel activations do not walk
    /// /Applications on every keystroke, while newly installed apps become visible
    /// without restarting Luma.
    func refresh(maxAge: TimeInterval = 30, force: Bool = false) {
        if !force, let lastScanDate, Date().timeIntervalSince(lastScanDate) < maxAge {
            return
        }
        if isScanning {
            pendingRefresh = true
            return
        }
        isScanning = true
        let roots = roots
        DispatchQueue.global(qos: .utility).async { [weak self] in
            let scanned = Self.scan(roots: roots)
            DispatchQueue.main.async {
                guard let self else { return }
                self.isScanning = false
                self.lastScanDate = Date()
                if scanned != self.applications {
                    self.applications = scanned
                }
                if self.pendingRefresh {
                    self.pendingRefresh = false
                    self.refresh(force: true)
                }
            }
        }
    }

    func search(_ query: String, limit: Int = 12) -> [InstalledApplication] {
        let ranked = applications.compactMap { application -> (InstalledApplication, Int)? in
            guard let score = SearchMatcher.score(
                query: query,
                title: application.name,
                keywords: application.bundleIdentifier.map { [$0] } ?? []
            ) else { return nil }
            return (application, score)
        }
        .sorted { lhs, rhs in
            lhs.1 == rhs.1
                ? lhs.0.name.localizedStandardCompare(rhs.0.name) == .orderedAscending
                : lhs.1 > rhs.1
        }
        return Array(ranked.prefix(limit).map(\.0))
    }

    static func scan(roots: [URL], fileManager: FileManager = .default) -> [InstalledApplication] {
        var found: [String: InstalledApplication] = [:]
        let keys: [URLResourceKey] = [.isDirectoryKey, .localizedNameKey]

        for root in roots where fileManager.fileExists(atPath: root.path) {
            guard let enumerator = fileManager.enumerator(
                at: root,
                includingPropertiesForKeys: keys,
                options: [.skipsHiddenFiles, .skipsPackageDescendants]
            ) else { continue }

            for case let url as URL in enumerator {
                guard url.pathExtension.lowercased() == "app" else { continue }
                enumerator.skipDescendants()
                let values = try? url.resourceValues(forKeys: Set(keys))
                guard values?.isDirectory == true else { continue }
                let name = values?.localizedName
                    ?? url.deletingPathExtension().lastPathComponent
                let application = InstalledApplication(
                    url: url,
                    name: name.replacingOccurrences(of: ".app", with: ""),
                    bundleIdentifier: Bundle(url: url)?.bundleIdentifier
                )
                found[url.standardizedFileURL.path] = application
            }
        }

        return found.values.sorted {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
    }

    static var standardRoots: [URL] {
        var roots = [
            URL(fileURLWithPath: "/Applications", isDirectory: true),
            URL(fileURLWithPath: "/System/Applications", isDirectory: true),
            URL(fileURLWithPath: "/System/Library/CoreServices/Applications", isDirectory: true)
        ]
        let homeApplications = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Applications", isDirectory: true)
        roots.append(homeApplications)
        return roots
    }
}
