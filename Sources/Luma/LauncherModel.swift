import AppKit
import Combine
import SwiftUI

enum LauncherPresentation: Equatable {
    case search
    case results
    case plugin
    case settings
}

/// 首页「最近使用」网格中的一格，可能来自插件或本机 App。
struct RecentTileItem: Identifiable {
    enum Source: Equatable {
        case plugin(Plugin)
        case application(InstalledApplication)
    }

    let source: Source
    let title: String

    var id: String {
        switch source {
        case .plugin(let plugin): "plugin:\(plugin.id)"
        case .application(let application): "application:\(application.id)"
        }
    }

    var symbol: String? {
        guard case .plugin(let plugin) = source else { return nil }
        return plugin.symbol
    }

    var tint: Color {
        guard case .plugin(let plugin) = source else { return .accentColor }
        return plugin.tint
    }

    var applicationURL: URL? {
        guard case .application(let application) = source else { return nil }
        return application.url
    }

    static func plugin(_ plugin: Plugin) -> RecentTileItem {
        RecentTileItem(source: .plugin(plugin), title: plugin.title)
    }

    static func application(_ application: InstalledApplication) -> RecentTileItem {
        RecentTileItem(source: .application(application), title: application.name)
    }
}

/// 首页网格的一段；平铺布局只有一段，分组布局在插件与应用之间留一根分隔线。
struct RecentTileSection: Identifiable {
    let id: String
    let items: [RecentTileItem]
    /// 单行横向滚动，不换行（分组模式下的插件区）。
    var scrollsHorizontally: Bool = false

    func rows(columns: Int) -> [[RecentTileItem]] {
        guard columns > 0 else { return items.isEmpty ? [] : [items] }
        return stride(from: 0, to: items.count, by: columns).map {
            Array(items[$0..<min($0 + columns, items.count)])
        }
    }
}

enum LauncherSearchResult: Identifiable {
    case calculation(String)
    case plugin(Plugin)
    case application(InstalledApplication)
    case file(IndexedFile)

    var id: String {
        switch self {
        case .calculation(let value): "calculation:\(value)"
        case .plugin(let value): "plugin:\(value.id)"
        case .application(let value): "application:\(value.id)"
        case .file(let value): "file:\(value.id)"
        }
    }
}

@MainActor
final class LauncherModel: ObservableObject {
    static let defaultExpandedWindowHeight: CGFloat = 666
    /// 日历页在日历网格下方还有当天事件列表，需要更高的默认面板。
    static let calendarExpandedWindowHeight: CGFloat = 740

    /// 首屏横向布局下每个分区展示的最近条目上限。
    static let horizontalRecentItemLimit = 15

    /// 首屏平铺与分类筛选下一次展示的最近条目上限。
    static let recentItemLimit = 9

    @Published var query = "" {
        didSet {
            guard query != oldValue else { return }
            selectedResult = 0
            if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                selectedPlugin = nil
                isShowingSettings = false
            }
        }
    }
    @Published var selectedPlugin: Plugin? = nil
    @Published var isShowingSettings = false
    @Published var pendingSettingsSection: SettingsSection?
    /// 面板「固定/脱离」状态：固定时面板失去焦点不再自动收起，
    /// 便于拖拽文件（文件传输）等跨应用操作。
    @Published var isPinned = false
    @Published var selectedResult = 0
    @Published var isShowingActions = false
    @Published var recentSelection = 0
    /// 只有键盘导航后才高亮网格选中项，指针操作时保持与系统一致的干净外观。
    @Published private(set) var isRecentSelectionActive = false
    @Published var recentDisplayMode: RecentSearchDisplayMode = .vertical
    @Published private(set) var selectedText = ""
    @Published private(set) var focusRequest = 0

    let clipboard: ClipboardMonitor
    let pluginSettings: PluginSettings
    let installedApps: InstalledAppIndex
    let recentUsage: RecentUsageStore
    let fileSearch: FileSearchIndex
    private let applicationOpener: (URL) -> Bool
    private var cancellables = Set<AnyCancellable>()

    init(
        clipboard: ClipboardMonitor,
        pluginSettings: PluginSettings,
        installedApps: InstalledAppIndex,
        recentUsage: RecentUsageStore = RecentUsageStore(),
        fileSearch: FileSearchIndex,
        applicationOpener: @escaping (URL) -> Bool = { NSWorkspace.shared.open($0) }
    ) {
        self.clipboard = clipboard
        self.pluginSettings = pluginSettings
        self.installedApps = installedApps
        self.recentUsage = recentUsage
        self.fileSearch = fileSearch
        self.applicationOpener = applicationOpener
        clipboard.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        pluginSettings.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        installedApps.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        recentUsage.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        fileSearch.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        $query
            .debounce(for: .milliseconds(120), scheduler: RunLoop.main)
            .sink { [weak fileSearch] value in
                Task { @MainActor in fileSearch?.search(value) }
            }
            .store(in: &cancellables)
    }

    private func rankedPluginMatches() -> [(plugin: Plugin, score: Int)] {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return [] }
        return pluginSettings.enabledPlugins.compactMap { plugin in
            guard let score = SearchMatcher.score(
                query: value,
                title: plugin.title,
                keywords: pluginSettings.keywords(for: plugin)
            ) else { return nil }
            let bonus = recentUsage.frecencyBonus(for: "plugin:\(plugin.rawValue)")
            return (plugin, score + bonus)
        }
        .sorted { lhs, rhs in
            lhs.score == rhs.score
                ? lhs.plugin.title.localizedStandardCompare(rhs.plugin.title) == .orderedAscending
                : lhs.score > rhs.score
        }
    }

    var filteredPlugins: [Plugin] {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return pluginSettings.enabledPlugins }
        return rankedPluginMatches().map(\.plugin)
    }

    var instantCalculation: String? {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, value.rangeOfCharacter(from: .decimalDigits) != nil else { return nil }
        guard let result = try? ExpressionEvaluator.evaluate(value) else { return nil }
        return ExpressionEvaluator.display(result)
    }

    private func rankedApplicationMatches() -> [(application: InstalledApplication, score: Int)] {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return [] }
        return installedApps.applications.compactMap { application in
            guard let score = SearchMatcher.score(
                query: value,
                title: application.name,
                keywords: application.bundleIdentifier.map { [$0] } ?? []
            ) else { return nil }
            let bonus = recentUsage.frecencyBonus(for: "application:\(application.url.path)")
            return (application, score + bonus)
        }
        .sorted { lhs, rhs in
            lhs.score == rhs.score
                ? lhs.application.name.localizedStandardCompare(rhs.application.name) == .orderedAscending
                : lhs.score > rhs.score
        }
    }

    var filteredApplications: [InstalledApplication] {
        Array(rankedApplicationMatches().prefix(12).map(\.application))
    }

    var searchResults: [LauncherSearchResult] {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return [] }

        struct RankedResult {
            let result: LauncherSearchResult
            let score: Int
            let priority: Int
            let id: String
        }

        var ranked: [RankedResult] = []
        if let instantCalculation {
            ranked.append(RankedResult(
                result: .calculation(instantCalculation),
                score: 20_000,
                priority: 0,
                id: "calculation:\(instantCalculation)"
            ))
        }
        for (plugin, score) in rankedPluginMatches() {
            ranked.append(RankedResult(
                result: .plugin(plugin),
                score: score,
                priority: 1,
                id: "plugin:\(plugin.id)"
            ))
        }
        for (application, score) in rankedApplicationMatches().prefix(12) {
            ranked.append(RankedResult(
                result: .application(application),
                score: score,
                priority: 2,
                id: "application:\(application.id)"
            ))
        }
        for file in fileSearch.results {
            let score = SearchMatcher.score(
                query: value,
                title: file.name,
                keywords: [file.url.path]
            ) ?? 0
            ranked.append(RankedResult(
                result: .file(file),
                score: score,
                priority: 3,
                id: "file:\(file.id)"
            ))
        }
        return ranked.sorted { lhs, rhs in
            if lhs.score != rhs.score { return lhs.score > rhs.score }
            if lhs.priority != rhs.priority { return lhs.priority < rhs.priority }
            return lhs.id < rhs.id
        }.map(\.result)
    }

    private var availableRecentItems: [RecentUsageItem] {
        recentUsage.items.filter { item in
            switch item.kind {
            case .plugin:
                guard let plugin = item.plugin else { return false }
                return self.pluginSettings.isEnabled(plugin)
            case .application:
                guard let application = item.application else { return false }
                return FileManager.default.fileExists(atPath: application.url.path)
            }
        }
    }

    var recentItems: [RecentUsageItem] {
        Array(availableRecentItems.prefix(Self.recentItemLimit))
    }

    func horizontalRecentItems(of kind: RecentUsageKind) -> [RecentUsageItem] {
        Array(
            availableRecentItems.lazy
                .filter { $0.kind == kind }
                .prefix(Self.horizontalRecentItemLimit)
        )
    }

    // MARK: - 首页最近使用

    var recentSections: [RecentTileSection] {
        recentSections(displayMode: recentDisplayMode)
    }

    func recentSections(displayMode: RecentSearchDisplayMode) -> [RecentTileSection] {
        switch displayMode {
        case .vertical:
            return [
                RecentTileSection(
                    id: "recent",
                    items: recentItems.map(tileItem(for:))
                )
            ]
        case .horizontal:
            return [
                RecentTileSection(
                    id: "recent.plugins",
                    items: horizontalRecentItems(of: .plugin).map(tileItem(for:)),
                    scrollsHorizontally: true
                ),
                RecentTileSection(
                    id: "recent.applications",
                    items: horizontalRecentItems(of: .application).map(tileItem(for:))
                )
            ]
        }
    }

    private func tileItem(for item: RecentUsageItem) -> RecentTileItem {
        if let plugin = item.plugin { return .plugin(plugin) }
        if let application = item.application { return .application(application) }
        return .plugin(.clipboard)
    }

    var recentTileItems: [RecentTileItem] {
        recentSections.flatMap(\.items)
    }

    var recentTileIndexMap: [String: Int] {
        var map: [String: Int] = [:]
        for (index, item) in recentTileItems.enumerated() {
            map[item.id] = index
        }
        return map
    }

    var selectedRecentTileID: String? {
        let items = recentTileItems
        guard items.indices.contains(recentSelection) else { return nil }
        return items[recentSelection].id
    }

    /// 每个分区在网格里的形状：单行滚动区只有一行，其余按 `columns` 换行。
    private struct RecentSectionShape {
        let itemCount: Int
        let columnsPerRow: Int

        var rowCount: Int {
            guard itemCount > 0, columnsPerRow > 0 else { return 0 }
            return (itemCount + columnsPerRow - 1) / columnsPerRow
        }
    }

    private var recentSectionShapes: [RecentSectionShape] {
        recentSections.map { section in
            RecentSectionShape(
                itemCount: section.items.count,
                columnsPerRow: section.scrollsHorizontally
                    ? max(1, section.items.count)
                    : LumaGridMetrics.columns
            )
        }
    }

    func moveRecentSelection(horizontal: Int, vertical: Int) {
        let shapes = recentSectionShapes
        let total = shapes.reduce(0) { $0 + $1.itemCount }
        guard total > 0 else {
            recentSelection = 0
            isRecentSelectionActive = false
            return
        }

        let current = min(max(0, recentSelection), total - 1)
        var sectionIndex = 0
        var sectionStart = 0
        for (index, shape) in shapes.enumerated() {
            if current < sectionStart + shape.itemCount { sectionIndex = index; break }
            sectionStart += shape.itemCount
        }
        let shape = shapes[sectionIndex]
        let columns = max(1, shape.columnsPerRow)
        let local = current - sectionStart
        var row = local / columns
        var column = local % columns

        if vertical != 0 {
            let targetRow = row + vertical
            if targetRow < 0 || targetRow >= shape.rowCount {
                // 纵向越出本区：落到相邻分区，尽量保持列号。
                let neighbour = targetRow < 0 ? sectionIndex - 1 : sectionIndex + 1
                if shapes.indices.contains(neighbour), shapes[neighbour].itemCount > 0 {
                    let neighbourShape = shapes[neighbour]
                    let neighbourColumns = max(1, neighbourShape.columnsPerRow)
                    let neighbourRow = targetRow < 0 ? neighbourShape.rowCount - 1 : 0
                    let neighbourLocal = min(
                        neighbourRow * neighbourColumns + min(column, neighbourColumns - 1),
                        neighbourShape.itemCount - 1
                    )
                    recentSelection = shapes[0..<neighbour].reduce(0) { $0 + $1.itemCount } + neighbourLocal
                    isRecentSelectionActive = true
                    return
                }
                row = min(max(0, targetRow), shape.rowCount - 1)
            } else {
                row = targetRow
            }
        }

        if horizontal != 0 {
            column = min(max(0, column + horizontal), columns - 1)
        }

        recentSelection = min(sectionStart + row * columns + column, sectionStart + shape.itemCount - 1)
        isRecentSelectionActive = true
    }

    func activateRecentSelection() {
        guard let id = selectedRecentTileID,
              let item = recentTileItems.first(where: { $0.id == id }) else { return }
        activate(item)
    }

    func activate(_ item: RecentTileItem) {
        switch item.source {
        case .plugin(let plugin):
            openPlugin(plugin)
        case .application(let application):
            openApplication(application)
        }
    }


    var presentation: LauncherPresentation {
        if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return .results }
        if isShowingSettings { return .settings }
        if selectedPlugin != nil { return .plugin }
        return .search
    }

    var windowHeightContext: LauncherWindowHeightContext {
        switch presentation {
        case .search:
            return .search
        case .results:
            return .results
        case .settings:
            return .settings
        case .plugin:
            return .plugin(selectedPlugin?.rawValue ?? "unknown")
        }
    }

    var preferredWindowHeight: CGFloat {
        preferredWindowHeight(recentDisplayMode: recentDisplayMode)
    }

    func preferredWindowHeight(recentDisplayMode: RecentSearchDisplayMode) -> CGFloat {
        switch presentation {
        case .search:
            return Self.recentPanelHeight(sections: recentSections(displayMode: recentDisplayMode))
        case .results:
            return 430
        case .plugin:
            return selectedPlugin == .calendar
                ? Self.calendarExpandedWindowHeight
                : Self.defaultExpandedWindowHeight
        case .settings:
            return Self.defaultExpandedWindowHeight
        }
    }

    /// 首页高度：外壳 + 网格（仅分区之间保留一根分隔线）。
    static func recentPanelHeight(sections: [RecentTileSection]) -> CGFloat {
        var height = LumaChromeMetrics.headerHeight + LumaChromeMetrics.hairline
            + LumaGridMetrics.gridTopPadding
            + LumaGridMetrics.gridBottomPadding

        let visibleSections = sections.filter { !$0.items.isEmpty }
        guard !visibleSections.isEmpty else {
            return height + LumaGridMetrics.emptyStateHeight
        }

        for (index, section) in visibleSections.enumerated() {
            if index > 0 {
                height += LumaChromeMetrics.hairline + LumaGridMetrics.applicationSectionSpacing
            }
            // 单行滚动区永远只占一行，不随条目数增高。
            let rows = section.scrollsHorizontally ? 1 : LumaGridMetrics.rows(count: section.items.count)
            height += CGFloat(rows) * LumaGridMetrics.rowPitch
        }
        return height
    }

    func prepareForPresentation(query initialQuery: String = "") {
        selectedPlugin = nil
        isShowingSettings = false
        selectedResult = 0
        recentSelection = 0
        isRecentSelectionActive = false
        query = initialQuery
        selectedText = SelectedTextReader.read()
        if openOnlyMatchingPlugin() { return }
        requestSearchFocus()
    }

    @discardableResult
    private func openOnlyMatchingPlugin() -> Bool {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty,
              instantCalculation == nil,
              filteredApplications.isEmpty,
              filteredPlugins.count == 1,
              let plugin = filteredPlugins.first else { return false }
        openPlugin(plugin)
        return true
    }

    func requestSearchFocus() {
        focusRequest += 1
    }

    func activateSelected() {
        if presentation == .search {
            activateRecentSelection()
            return
        }
        guard searchResults.indices.contains(selectedResult) else { return }
        activate(searchResults[selectedResult])
    }

    func moveSelection(_ delta: Int) {
        if presentation == .search {
            moveRecentSelection(horizontal: 0, vertical: delta)
            return
        }
        let count = searchResults.count
        guard count > 0 else { selectedResult = 0; return }
        selectedResult = (selectedResult + delta + count) % count
        isShowingActions = false
    }

    /// 左右方向键：首屏在网格中横向移动，搜索结果中展开操作栏。返回是否已消费该按键。
    func moveSelectionHorizontally(_ delta: Int) -> Bool {
        if presentation == .search {
            moveRecentSelection(horizontal: delta, vertical: 0)
            return true
        }
        guard delta > 0 else { return false }
        toggleActions()
        return true
    }

    func activate(_ result: LauncherSearchResult) {
        switch result {
        case .calculation(let value): clipboard.copy(value)
        case .plugin(let plugin): openPlugin(plugin)
        case .application(let application): openApplication(application)
        case .file(let file): NSWorkspace.shared.open(file.url); returnToSearch()
        }
    }

    func toggleActions() {
        guard searchResults.indices.contains(selectedResult) else { return }
        isShowingActions.toggle()
    }

    func copySelectedValue() {
        guard searchResults.indices.contains(selectedResult) else { return }
        switch searchResults[selectedResult] {
        case .calculation(let value): clipboard.copy(value)
        case .plugin(let plugin): clipboard.copy(plugin.title)
        case .application(let app): clipboard.copy(app.url.path)
        case .file(let file): clipboard.copy(file.url.path)
        }
    }

    func revealSelectedInFinder() {
        guard searchResults.indices.contains(selectedResult) else { return }
        let url: URL?
        switch searchResults[selectedResult] {
        case .application(let app): url = app.url
        case .file(let file): url = file.url
        default: url = nil
        }
        if let url { NSWorkspace.shared.activateFileViewerSelecting([url]) }
    }

    func openPlugin(_ plugin: Plugin, input: String? = nil) {
        recentUsage.record(plugin: plugin)
        query = ""
        isShowingSettings = false
        if let input { selectedText = input }
        selectedPlugin = plugin
        selectedResult = 0
        isShowingActions = false
    }

    func openApplication(_ application: InstalledApplication) {
        if applicationOpener(application.url) {
            recentUsage.record(application: application)
            returnToSearch()
        }
    }

    func showSettings(section: SettingsSection? = nil) {
        query = ""
        selectedPlugin = nil
        pendingSettingsSection = section
        isShowingSettings = true
        selectedResult = 0
    }

    func returnToSearch() {
        query = ""
        selectedPlugin = nil
        pendingSettingsSection = nil
        isShowingSettings = false
        selectedResult = 0
        recentSelection = 0
        isRecentSelectionActive = false
        requestSearchFocus()
    }

    func handleEscape() -> Bool {
        if presentation != .search {
            returnToSearch()
            return true
        }
        return false
    }
}
