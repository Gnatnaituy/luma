import AppKit

enum ClipboardKind: String, CaseIterable, Identifiable {
    case text
    case image
    case file
    case link

    var id: String { rawValue }

    var title: String {
        switch self {
        case .text: L10n.text("文本", "Text")
        case .image: L10n.text("图片", "Image")
        case .file: L10n.text("文件", "File")
        case .link: L10n.text("链接", "Link")
        }
    }

    var symbol: String {
        switch self {
        case .text: "text.alignleft"
        case .image: "photo"
        case .file: "doc"
        case .link: "link"
        }
    }
}

enum ClipboardFilter: String, CaseIterable, Identifiable {
    case all
    case favorites
    case text
    case image
    case file
    case link

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: L10n.text("全部", "All")
        case .favorites: L10n.text("收藏", "Favorites")
        case .text: L10n.text("文本", "Text")
        case .image: L10n.text("图片", "Images")
        case .file: L10n.text("文件", "Files")
        case .link: L10n.text("链接", "Links")
        }
    }
}

enum ClipboardPayload: Equatable {
    case text(String)
    case image(ClipboardImage)
    case files([URL])
    case link(URL)
}

struct ClipboardEntry: Identifiable, Equatable {
    let id: UUID
    let payload: ClipboardPayload
    let copiedAt: Date
    var isFavorite: Bool

    init(id: UUID = UUID(), payload: ClipboardPayload, copiedAt: Date = Date(), isFavorite: Bool = false) {
        self.id = id
        self.payload = payload
        self.copiedAt = copiedAt
        self.isFavorite = isFavorite
    }

    var kind: ClipboardKind {
        switch payload {
        case .text: .text
        case .image: .image
        case .files: .file
        case .link: .link
        }
    }

    var title: String {
        switch payload {
        case .text(let value): return value
        case .image: return L10n.text("剪贴板图片", "Clipboard Image")
        case .files(let urls):
            if urls.count == 1 { return urls[0].lastPathComponent }
            let additionalFileCount = urls.count - 1
            let englishSuffix = additionalFileCount == 1
                ? "1 more file"
                : "\(additionalFileCount) more files"
            return L10n.text(
                urls[0].lastPathComponent + " 等 " + String(urls.count) + " 个文件",
                urls[0].lastPathComponent + " and " + englishSuffix
            )
        case .link(let url): return url.absoluteString
        }
    }

    var searchDisplayTitle: String {
        let compactTitle = title
            .split(whereSeparator: \Character.isWhitespace)
            .joined(separator: " ")
        return compactTitle.isEmpty ? kind.title : compactTitle
    }

    func matchesSearch(_ query: String) -> Bool {
        let terms = query.split(whereSeparator: \Character.isWhitespace).map(String.init)
        guard !terms.isEmpty else { return false }

        let payloadText: String
        switch payload {
        case .text(let value):
            payloadText = value
        case .image:
            payloadText = "剪贴板图片 图片 image"
        case .files(let urls):
            payloadText = urls
                .flatMap { [$0.lastPathComponent, $0.path] }
                .joined(separator: " ")
        case .link(let url):
            payloadText = url.absoluteString
        }

        let searchableText = [payloadText, kind.title, isFavorite ? "收藏 favorite" : ""]
            .joined(separator: " ")
        return terms.allSatisfy(searchableText.localizedCaseInsensitiveContains)
    }
}

enum ClipboardHistory {
    static func inserting(
        _ payload: ClipboardPayload,
        into entries: [ClipboardEntry],
        copiedAt: Date = Date()
    ) -> [ClipboardEntry] {
        switch payload {
        case .text, .link:
            let duplicates = entries.filter { $0.payload == payload }
            let isFavorite = duplicates.contains(where: \.isFavorite)
            var updated = entries.filter { $0.payload != payload }
            updated.insert(
                ClipboardEntry(
                    payload: payload,
                    copiedAt: copiedAt,
                    isFavorite: isFavorite
                ),
                at: 0
            )
            return updated
        case .image, .files:
            guard entries.first?.payload != payload else { return entries }
            var updated = entries
            updated.insert(ClipboardEntry(payload: payload, copiedAt: copiedAt), at: 0)
            return updated
        }
    }

    /// 用户主动复制或粘贴一条已有记录后，把它移到最前并刷新时间：系统剪贴板此刻装的
    /// 就是它，「最新」应该指向它。id 不变，收藏状态取同内容各行中任意一行的收藏；
    /// 同一内容的其他行一并合并，不再依赖把系统剪贴板重新读回来去重。
    static func promoting(
        _ id: UUID,
        in entries: [ClipboardEntry],
        copiedAt: Date = Date()
    ) -> [ClipboardEntry] {
        guard let entry = entries.first(where: { $0.id == id }) else { return entries }
        let isFavorite = entries.contains { $0.payload == entry.payload && $0.isFavorite }
        var updated = entries.filter { $0.payload != entry.payload }
        updated.insert(
            ClipboardEntry(
                id: entry.id,
                payload: entry.payload,
                copiedAt: copiedAt,
                isFavorite: isFavorite
            ),
            at: 0
        )
        return updated
    }
}

final class ClipboardMonitor: ObservableObject {
    private static let maximumCapturedImageBytes = 64 * 1_024 * 1_024
    @Published private(set) var entries: [ClipboardEntry] = []
    @Published private(set) var retentionPeriod: ClipboardRetentionPeriod
    @Published private(set) var storageLimit: ClipboardStorageLimit
    @Published private(set) var imagePreviewSize: ClipboardImagePreviewSize
    private var lastChangeCount = NSPasteboard.general.changeCount
    private var timer: Timer?
    private let storage: ClipboardStorage?
    private let settings: UserDefaults
    private let persistenceQueue = DispatchQueue(label: "app.luma.clipboard.persistence", qos: .utility)
    private var queuedPersistenceSnapshot: [ClipboardEntry]?
    private var isPersistenceScheduled = false
    private var lastPurgeDate: Date
    private static let retentionKey = "luma.clipboard.retention.v1"
    private static let storageLimitKey = "luma.clipboard.storage-limit.v1"
    private static let imagePreviewSizeKey = "luma.clipboard.image-preview-size.v1"
    private static let storageFormatKey = "luma.clipboard.storage-format.v2"
    private static let currentStorageFormat = 2

    init(
        entries: [ClipboardEntry]? = nil,
        storage: ClipboardStorage? = nil,
        settings: UserDefaults = .standard,
        retentionPeriod: ClipboardRetentionPeriod? = nil,
        storageLimit: ClipboardStorageLimit? = nil,
        imagePreviewSize: ClipboardImagePreviewSize? = nil,
        referenceDate: Date = Date()
    ) {
        self.settings = settings
        let savedRetention = settings.string(forKey: Self.retentionKey).flatMap(ClipboardRetentionPeriod.init(rawValue:))
        let resolvedRetention = retentionPeriod ?? savedRetention ?? .threeMonths
        let savedStorageLimit = ClipboardStorageLimit(
            rawValue: settings.integer(forKey: Self.storageLimitKey)
        )
        let resolvedStorageLimit = storageLimit ?? savedStorageLimit ?? .fiveHundredMB
        let savedImagePreviewSize = settings.string(forKey: Self.imagePreviewSizeKey)
            .flatMap(ClipboardImagePreviewSize.init(rawValue:))
        self.retentionPeriod = resolvedRetention
        self.storageLimit = resolvedStorageLimit
        self.imagePreviewSize = imagePreviewSize ?? savedImagePreviewSize ?? .large
        self.lastPurgeDate = referenceDate

        let resolvedStorage = storage ?? (entries == nil ? ClipboardStorage() : nil)
        self.storage = resolvedStorage
        let loadedEntries = entries ?? resolvedStorage?.load() ?? []
        let retainedEntries = Self.enforcingStorageLimit(
            on: loadedEntries.filter {
            resolvedRetention.shouldKeep($0, relativeTo: referenceDate)
            },
            limit: resolvedStorageLimit
        )
        self.entries = retainedEntries

        let needsStorageMigration = settings.integer(forKey: Self.storageFormatKey)
            < Self.currentStorageFormat
        if retainedEntries.count != loadedEntries.count || needsStorageMigration,
           let resolvedStorage {
            persistenceQueue.async {
                resolvedStorage.save(retainedEntries)
                settings.set(Self.currentStorageFormat, forKey: Self.storageFormatKey)
            }
        }
    }

    func start() {
        captureIfNeeded(force: true)
        purgeExpired()
        timer = Timer.scheduledTimer(withTimeInterval: 0.8, repeats: true) { [weak self] _ in
            self?.tick()
        }
        timer?.tolerance = 0.25
    }

    func stop() {
        timer?.invalidate()
        timer = nil
        persist()
        flushPersistence()
    }

    func filteredEntries(_ filter: ClipboardFilter) -> [ClipboardEntry] {
        switch filter {
        case .all: entries
        case .favorites: entries.filter(\.isFavorite)
        case .text: entries.filter { $0.kind == .text }
        case .image: entries.filter { $0.kind == .image }
        case .file: entries.filter { $0.kind == .file }
        case .link: entries.filter { $0.kind == .link }
        }
    }

    func filteredEntries(_ filter: ClipboardFilter, matching query: String) -> [ClipboardEntry] {
        let filtered = filteredEntries(filter)
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return filtered }
        return filtered.filter { $0.matchesSearch(value) }
    }

    func copy(_ text: String) {
        write(.text(text))
    }

    func copy(_ entry: ClipboardEntry) {
        // 自己刚写进系统剪贴板的内容不算「新复制」：读回来的是系统重新编码过的字节
        // （writeObjects(NSImage) 只提供 TIFF），哈希必然和原始条目不同，再走 ingest
        // 就会在顶部多出一条一模一样的图片。这里只记下新的 changeCount 让轮询跳过它，
        // 再把条目本身移到最前。
        write(entry.payload, ingestingAfterWrite: false)
        let promoted = ClipboardHistory.promoting(entry.id, in: entries)
        guard promoted != entries else { return }
        entries = promoted
        persist()
    }

    /// 写入截图 PNG：既放到系统剪贴板，也直接进入本地历史，避免轮询读回时重复。
    func copyCapturedImage(_ data: Data) {
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setData(data, forType: .png)
        if let bitmap = NSBitmapImageRep(data: data),
           let tiff = bitmap.representation(using: .tiff, properties: [:]) {
            pasteboard.setData(tiff, forType: .tiff)
        }
        lastChangeCount = pasteboard.changeCount

        let image = ClipboardImage(data: data)
        let payload = ClipboardPayload.image(image)
        let contentHash = ClipboardImage.sha256(data)
        if let existing = entries.first(where: { entry in
            guard case .image(let stored) = entry.payload else { return false }
            if stored.inlineData != nil { return stored == image }
            return stored.fileURL?.lastPathComponent == contentHash + ".image"
        }) {
            let promoted = ClipboardHistory.promoting(existing.id, in: entries)
            if promoted != entries {
                entries = promoted
                persist()
            }
        } else {
            ingest(payload)
        }
    }

    func currentPlainText() -> String? {
        Self.plainText(from: .general)
    }

    static func plainText(from pasteboard: NSPasteboard) -> String? {
        guard case .text(let text) = readPayload(from: pasteboard) else { return nil }
        return text
    }

    func toggleFavorite(_ entry: ClipboardEntry) {
        guard let index = entries.firstIndex(where: { $0.id == entry.id }) else { return }
        entries[index].isFavorite.toggle()
        persist()
    }

    func remove(_ entry: ClipboardEntry) {
        entries.removeAll { $0.id == entry.id }
        persist()
    }

    func clearHistory() {
        entries.removeAll { !$0.isFavorite }
        persist()
    }

    func updateRetentionPeriod(_ period: ClipboardRetentionPeriod, referenceDate: Date = Date()) {
        guard retentionPeriod != period else { return }
        retentionPeriod = period
        settings.set(period.rawValue, forKey: Self.retentionKey)
        purgeExpired(referenceDate: referenceDate, forcePersistence: true)
    }

    func updateStorageLimit(_ limit: ClipboardStorageLimit) {
        guard storageLimit != limit else { return }
        storageLimit = limit
        settings.set(limit.rawValue, forKey: Self.storageLimitKey)
        enforceStorageLimit()
        persist()
    }

    func updateImagePreviewSize(_ size: ClipboardImagePreviewSize) {
        guard imagePreviewSize != size else { return }
        imagePreviewSize = size
        settings.set(size.rawValue, forKey: Self.imagePreviewSizeKey)
    }

    func purgeExpired(referenceDate: Date = Date(), forcePersistence: Bool = false) {
        lastPurgeDate = referenceDate
        let originalCount = entries.count
        entries.removeAll { !retentionPeriod.shouldKeep($0, relativeTo: referenceDate) }
        if forcePersistence || entries.count != originalCount {
            persist()
        }
    }

    func flushPersistence() {
        guard let storage else {
            persistenceQueue.sync {}
            return
        }
        let snapshot = entries
        var persistedImages: [UUID: URL] = [:]
        persistenceQueue.sync {
            queuedPersistenceSnapshot = nil
            isPersistenceScheduled = false
            persistedImages = storage.save(snapshot)
        }
        releasePersistedImageData(persistedImages)
    }

    /// 把已经落盘的图片从「内存原图」换成「文件引用」。
    ///
    /// 只按 entry id 匹配，并且要求该条目此刻仍是内联图片，因此期间新增、删除或
    /// 收藏都不会被这次替换影响。
    private func releasePersistedImageData(_ persistedImages: [UUID: URL]) {
        guard !persistedImages.isEmpty else { return }
        var updated = entries
        var didChange = false
        for index in updated.indices {
            guard case .image(let image) = updated[index].payload,
                  image.inlineData != nil,
                  let fileURL = persistedImages[updated[index].id] else { continue }
            let entry = updated[index]
            updated[index] = ClipboardEntry(
                id: entry.id,
                payload: .image(ClipboardImage(fileURL: fileURL)),
                copiedAt: entry.copiedAt,
                isFavorite: entry.isFavorite
            )
            didChange = true
        }
        guard didChange else { return }
        entries = updated
    }

    private func write(_ payload: ClipboardPayload, ingestingAfterWrite: Bool = true) {
        let pasteboard = NSPasteboard.general
        Self.write(payload, to: pasteboard)
        guard ingestingAfterWrite else {
            lastChangeCount = pasteboard.changeCount
            return
        }
        captureIfNeeded(force: true)
    }

    static func write(_ payload: ClipboardPayload, to pasteboard: NSPasteboard) {
        pasteboard.clearContents()
        switch payload {
        case .text(let text):
            pasteboard.setString(text, forType: .string)
        case .link(let url):
            pasteboard.writeObjects([url as NSURL])
            pasteboard.setString(url.absoluteString, forType: .string)
        case .files(let urls):
            pasteboard.writeObjects(urls.map { $0 as NSURL })
        case .image(let storedImage):
            if let image = storedImage.makeImage() {
                pasteboard.writeObjects([image])
            }
        }
    }

    private func captureIfNeeded(force: Bool = false) {
        let pasteboard = NSPasteboard.general
        guard force || pasteboard.changeCount != lastChangeCount else { return }
        lastChangeCount = pasteboard.changeCount
        guard let payload = Self.readPayload(from: pasteboard) else { return }
        ingest(payload)
    }

    /// 记录一份新的剪贴板内容。`captureIfNeeded` 的落点，测试也用它绕过真实剪贴板。
    func ingest(_ payload: ClipboardPayload) {
        let updatedEntries = ClipboardHistory.inserting(payload, into: entries)
        guard updatedEntries != entries else { return }
        entries = updatedEntries
        enforceStorageLimit()
        persist()
    }

    static func readPayload(from pasteboard: NSPasteboard) -> ClipboardPayload? {
        if let urls = pasteboard.readObjects(
            forClasses: [NSURL.self],
            options: [.urlReadingFileURLsOnly: true]
        ) as? [URL], !urls.isEmpty {
            return .files(urls)
        }

        for type in [NSPasteboard.PasteboardType.png, .tiff] {
            guard let data = pasteboard.data(forType: type),
                  data.count <= maximumCapturedImageBytes,
                  NSImage(data: data) != nil else { continue }
            return .image(ClipboardImage(data: data))
        }

        let text = pasteboard.string(forType: .URL) ?? pasteboard.string(forType: .string)
        guard let text, !text.isEmpty else { return nil }
        if let url = URL(string: text), let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme) {
            return .link(url)
        }
        return .text(text)
    }

    private func tick() {
        captureIfNeeded()
        if Date().timeIntervalSince(lastPurgeDate) >= 60 * 60 {
            purgeExpired()
        }
    }

    private func persist() {
        guard let storage else { return }
        let snapshot = entries
        persistenceQueue.async { [weak self] in
            guard let self else { return }
            self.queuedPersistenceSnapshot = snapshot
            guard !self.isPersistenceScheduled else { return }
            self.isPersistenceScheduled = true
            self.persistenceQueue.asyncAfter(deadline: .now() + 0.15) { [weak self] in
                guard let self else { return }
                self.isPersistenceScheduled = false
                guard let latest = self.queuedPersistenceSnapshot else { return }
                self.queuedPersistenceSnapshot = nil
                let persistedImages = storage.save(latest)
                guard !persistedImages.isEmpty else { return }
                DispatchQueue.main.async { [weak self] in
                    self?.releasePersistedImageData(persistedImages)
                }
            }
        }
    }

    private func enforceStorageLimit() {
        entries = Self.enforcingStorageLimit(on: entries, limit: storageLimit)
    }

    static func enforcingStorageLimit(
        on entries: [ClipboardEntry],
        limit: ClipboardStorageLimit
    ) -> [ClipboardEntry] {
        var countedImages = Set<String>()
        var usedBytes: Int64 = 0

        for entry in entries where entry.isFavorite {
            guard case .image(let image) = entry.payload,
                  countedImages.insert(image.storageIdentity).inserted else { continue }
            usedBytes += image.storageByteCount
        }

        return entries.filter { entry in
            guard case .image(let image) = entry.payload else { return true }
            let identity = image.storageIdentity
            if entry.isFavorite || countedImages.contains(identity) { return true }
            let size = image.storageByteCount
            guard usedBytes + size <= limit.maximumBytes else { return false }
            countedImages.insert(identity)
            usedBytes += size
            return true
        }
    }
}
