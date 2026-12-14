import Combine
import Foundation

// MARK: - 纯函数合并（协议 §6）

/// 两端共享的合并算法。`SyncMergeTests` 用 `docs/fixtures/sync` 下的共享用例
/// 与 Android 端 `MergeEngine` 对齐语义：同样输入必须产生同样结果。
enum SyncMerge {
    static func merge(local: SyncEnvelope, remote: SyncEnvelope, nowSeconds: Double) -> SyncEnvelope {
        var datasets: [String: SyncDataset] = [:]
        for key in Set(local.datasets.keys).union(remote.datasets.keys).sorted() {
            switch (local.datasets[key], remote.datasets[key]) {
            case (nil, let remoteDataset?):
                datasets[key] = cleaned(remoteDataset, nowSeconds: nowSeconds)
            case (let localDataset?, nil):
                datasets[key] = cleaned(localDataset, nowSeconds: nowSeconds)
            case (nil, nil):
                continue
            case (let localDataset?, let remoteDataset?):
                datasets[key] = cleaned(merged(localDataset, remoteDataset), nowSeconds: nowSeconds)
            }
        }
        // 合并结果的头部按规范保留 local 原样（协议 §6）。
        return SyncEnvelope(
            protocolVersion: local.protocolVersion,
            deviceId: local.deviceId,
            deviceName: local.deviceName,
            platform: local.platform,
            appVersion: local.appVersion,
            syncedAt: local.syncedAt,
            datasets: datasets
        )
    }

    /// 逐 id 合并两个同名数据集，结果按 id 字典序排序。
    static func merged(_ local: SyncDataset, _ remote: SyncDataset) -> SyncDataset {
        var byID: [String: SyncRecord] = [:]
        for record in local.records {
            byID[record.id] = record
        }
        for record in remote.records {
            if let existing = byID[record.id] {
                byID[record.id] = winner(existing, record)
            } else {
                byID[record.id] = record
            }
        }
        return SyncDataset(records: byID.values.sorted { $0.id < $1.id })
    }

    /// 完全确定的胜者：updatedAt 大者胜，平局比 deviceId 字典序大者，
    /// 再平局比 payload 规范形大者（墓碑视为 payload={}，协议 §6 winner）。
    static func winner(_ local: SyncRecord, _ remote: SyncRecord) -> SyncRecord {
        if local.updatedAt != remote.updatedAt {
            return local.updatedAt > remote.updatedAt ? local : remote
        }
        if local.deviceId != remote.deviceId {
            return local.deviceId > remote.deviceId ? local : remote
        }
        let localPayload = local.isTombstone ? "{}" : local.payload.canonicalText
        let remotePayload = remote.isTombstone ? "{}" : remote.payload.canonicalText
        return localPayload >= remotePayload ? local : remote
    }

    /// 丢弃超过保留期的墓碑（协议 §6）。存活记录与新鲜墓碑原样保留。
    static func cleaned(_ dataset: SyncDataset, nowSeconds: Double) -> SyncDataset {
        let cutoff = nowSeconds - SyncTime.tombstoneRetentionSeconds
        let records = dataset.records.filter { record in
            guard record.isTombstone else { return true }
            return record.updatedAt >= cutoff
        }
        return SyncDataset(records: records)
    }
}

// MARK: - 同步引擎

/// 把四个插件 store 与同步信封连起来：
///
/// - 观察 store 变更，在旁路元数据里记 `updatedAt` 与墓碑（协议 §5，存储格式零改动）；
/// - `buildEnvelope` 导出本端全量状态（存活记录 + 保留期内的墓碑）；
/// - `applyMerged` 把合并结果写回 store（引擎自己引发的变更不再重新打戳）。
///
/// 引擎在主线程上与 store 交互；`SyncServer` 的网络线程通过 `handleSync` 汇入。
@MainActor
final class SyncEngine: ObservableObject {
    static let metaStorageKey = "luma.sync.meta.v2"
    static let deviceIdStorageKey = "luma.sync.device-id.v1"
    static let secretsToggleStorageKey = "luma.sync.twofactor-secrets.v1"

    static let calendarDataset = "calendar.events"
    static let weatherLocationsDataset = "weather.locations"
    static let weatherSourceDataset = "weather.dataSource"
    static let watchlistDataset = "stocks.watchlist"
    static let colorThemeDataset = "stocks.colorTheme"
    static let stockSourceDataset = "stocks.dataSource"
    static let accountsDataset = "twofactor.accounts"
    static let secretsDataset = "twofactor.secrets"

    struct RecordMeta: Codable, Equatable {
        var deviceId: String
        var updatedAt: Double
        var deletedAt: Double?
    }

    /// 「同步两步验证密钥」开关。默认关闭；打开后密钥才会进入信封（协议 §5）。
    @Published var secretsSyncEnabled: Bool {
        didSet {
            guard oldValue != secretsSyncEnabled else { return }
            defaults.set(secretsSyncEnabled, forKey: Self.secretsToggleStorageKey)
            if secretsSyncEnabled { snapshotSecretsBaseline() }
        }
    }

    private let defaults: UserDefaults
    let deviceId: String
    private let calendar: CalendarEventStore
    private let weather: WeatherStore
    private let stocks: StockStore
    private let twoFactor: TwoFactorStore
    private let now: () -> Date
    private var cancellables: Set<AnyCancellable> = []
    private var isApplying = false

    /// datasetKey → id → 元数据。打戳与墓碑的唯一来源。
    private var meta: [String: [String: RecordMeta]] = [:]
    /// datasetKey → id → 上次观测的 payload，用于判定「改了」而不是「还在」。
    private var lastKnown: [String: [String: SyncJSON]] = [:]
    private var lastKnownSecrets: [String: String] = [:]

    init(
        defaults: UserDefaults = .standard,
        calendar: CalendarEventStore,
        weather: WeatherStore,
        stocks: StockStore,
        twoFactor: TwoFactorStore,
        now: @escaping () -> Date = Date.init
    ) {
        self.defaults = defaults
        self.calendar = calendar
        self.weather = weather
        self.stocks = stocks
        self.twoFactor = twoFactor
        self.now = now
        secretsSyncEnabled = defaults.object(forKey: Self.secretsToggleStorageKey) as? Bool ?? false

        if let stored = defaults.string(forKey: Self.deviceIdStorageKey),
           let id = UUID(uuidString: stored) {
            deviceId = id.uuidString.lowercased()
        } else {
            let id = UUID().uuidString.lowercased()
            defaults.set(id, forKey: Self.deviceIdStorageKey)
            deviceId = id
        }

        loadMeta()
        establishBaseline()
        observeStores()
    }

    // MARK: - 服务器入口

    /// `SyncServer` 的 `/v1/sync` 处理：合并远端信封、写回本地、返回合并结果。
    func handleSync(remote: SyncEnvelope) -> SyncEnvelope {
        let timestamp = now()
        let local = buildEnvelope(at: timestamp)
        let merged = SyncMerge.merge(
            local: local,
            remote: remote,
            nowSeconds: SyncTime.epochSeconds(timestamp)
        )
        applyMerged(merged, at: timestamp)
        return merged
    }

    // MARK: - 信封构建

    func buildEnvelope(at date: Date) -> SyncEnvelope {
        let timestamp = SyncTime.epochSeconds(date)
        var datasets: [String: SyncDataset] = [:]

        datasets[Self.calendarDataset] = assemble(
            key: Self.calendarDataset,
            live: calendar.events.map { ($0.id.uuidString.lowercased(), SyncEngine.payload(for: $0)) },
            bootstrap: { id, payload in
                // 引导规则（协议 §5）：优先 payload 的 createdAt。
                payload.objectValue?["createdAt"]?.numberValue ?? timestamp
            }
        )

        datasets[Self.weatherLocationsDataset] = assemble(
            key: Self.weatherLocationsDataset,
            live: weather.records.map { (String($0.location.id), SyncEngine.payload(for: $0.location)) },
            bootstrap: { _, _ in timestamp }
        )

        datasets[Self.weatherSourceDataset] = singleton(
            key: Self.weatherSourceDataset,
            value: weather.dataSource.rawValue,
            timestamp: timestamp
        )

        datasets[Self.watchlistDataset] = assemble(
            key: Self.watchlistDataset,
            live: stocks.records.map { ($0.symbol, SyncEngine.payload(for: SyncEngine.entry(for: $0))) },
            bootstrap: { _, _ in timestamp }
        )

        datasets[Self.colorThemeDataset] = singleton(
            key: Self.colorThemeDataset,
            value: stocks.colorTheme.rawValue,
            timestamp: timestamp
        )

        datasets[Self.stockSourceDataset] = singleton(
            key: Self.stockSourceDataset,
            value: stocks.dataSource.rawValue,
            timestamp: timestamp
        )

        datasets[Self.accountsDataset] = assemble(
            key: Self.accountsDataset,
            live: twoFactor.accounts.map { ($0.id.uuidString.lowercased(), SyncEngine.payload(for: $0)) },
            bootstrap: { id, payload in
                payload.objectValue?["createdAt"]?.numberValue ?? timestamp
            }
        )

        if secretsSyncEnabled {
            datasets[Self.secretsDataset] = assemble(
                key: Self.secretsDataset,
                live: currentSecrets().compactMap { id, secret in
                    secret.isEmpty ? nil : (id, .object(["secret": .string(secret)]))
                },
                bootstrap: { _, _ in timestamp }
            )
        }

        return SyncEnvelope(
            protocolVersion: 1,
            deviceId: deviceId,
            deviceName: Host.current().localizedName ?? "Mac",
            platform: "macos",
            appVersion: Self.appVersion,
            syncedAt: timestamp,
            datasets: datasets
        )
    }

    /// 数据集装配：存活记录带上旁路元数据里的时间戳（无元数据按引导规则补），
    /// 保留期内的墓碑一并带上，结果按 id 排序。
    private func assemble(
        key: String,
        live: [(id: String, payload: SyncJSON)],
        bootstrap: (String, SyncJSON) -> Double
    ) -> SyncDataset {
        var records: [SyncRecord] = []
        for (id, payload) in live {
            let stored = meta[key]?[id]
            records.append(SyncRecord(
                id: id,
                deviceId: stored?.deviceId ?? deviceId,
                updatedAt: stored?.updatedAt ?? bootstrap(id, payload),
                deletedAt: nil,
                payload: payload
            ))
        }
        appendTombstones(key, into: &records)
        return SyncDataset(records: records.sorted { $0.id < $1.id })
    }

    private func singleton(key: String, value: String, timestamp: Double) -> SyncDataset {
        assemble(
            key: key,
            live: [("default", .object(["value": .string(value)]))],
            bootstrap: { _, _ in timestamp }
        )
    }

    private func appendTombstones(_ key: String, into records: inout [SyncRecord]) {
        let nowSeconds = SyncTime.epochSeconds(now())
        let cutoff = nowSeconds - SyncTime.tombstoneRetentionSeconds
        for (id, metaRecord) in meta[key] ?? [:]
        where metaRecord.deletedAt != nil && metaRecord.updatedAt >= cutoff {
            records.append(SyncRecord(
                id: id,
                deviceId: metaRecord.deviceId,
                updatedAt: metaRecord.updatedAt,
                deletedAt: metaRecord.deletedAt,
                payload: .object([:])
            ))
        }
    }

    // MARK: - 应用合并结果

    func applyMerged(_ envelope: SyncEnvelope, at date: Date) {
        isApplying = true
        defer { isApplying = false }

        var addedWeatherLocations = false
        var addedWatchlistEntries = false

        if let dataset = envelope.datasets[Self.calendarDataset] {
            let events = dataset.records.compactMap { SyncEngine.event(from: $0) }
            calendar.replaceAll(events)
        }

        if let dataset = envelope.datasets[Self.weatherLocationsDataset] {
            let locations = dataset.records.compactMap { SyncEngine.location(from: $0) }
            addedWeatherLocations = weather.ensureLocations(locations)
        }

        if let dataset = envelope.datasets[Self.weatherSourceDataset],
           let value = dataset.records.first?.payload.objectValue?["value"]?.stringValue,
           let source = WeatherDataSource(rawValue: value) {
            weather.setDataSource(source)
        }

        if let dataset = envelope.datasets[Self.watchlistDataset] {
            let entries = dataset.records.compactMap { SyncEngine.entry(from: $0) }
            addedWatchlistEntries = stocks.ensureWatchlist(entries)
        }

        if let dataset = envelope.datasets[Self.colorThemeDataset],
           let value = dataset.records.first?.payload.objectValue?["value"]?.stringValue,
           let theme = StockColorTheme(rawValue: value) {
            stocks.setColorTheme(theme)
        }

        if let dataset = envelope.datasets[Self.stockSourceDataset],
           let value = dataset.records.first?.payload.objectValue?["value"]?.stringValue,
           let source = StockDataSource(rawValue: value) {
            stocks.setDataSource(source)
        }

        if let dataset = envelope.datasets[Self.accountsDataset] {
            twoFactor.replaceAllAccounts(dataset.records.compactMap { SyncEngine.account(from: $0) })
        }

        // 密钥数据集只在本端开关打开时应用（协议 §5）。
        if secretsSyncEnabled, let dataset = envelope.datasets[Self.secretsDataset] {
            var live: [UUID: String] = [:]
            var removed: [UUID] = []
            for record in dataset.records {
                guard let id = UUID(uuidString: record.id) else { continue }
                if record.isTombstone {
                    removed.append(id)
                } else if let secret = record.payload.objectValue?["secret"]?.stringValue {
                    live[id] = secret
                }
            }
            twoFactor.syncSetSecrets(live)
            twoFactor.syncRemoveSecrets(removed)
        }

        // 用合并结果的元数据覆盖旁路记录，并刷新观测基线，
        // 让下一次构建的信封与刚应用的合并结果一致。
        replaceMeta(with: envelope, at: date)
        refreshBaselines()

        // 新地点/新标的先落占位数据，再触发一次后台刷新补齐行情。
        if addedWeatherLocations || addedWatchlistEntries {
            Task { [weak weather, weak stocks] in
                if addedWeatherLocations { await weather?.refreshAll() }
                if addedWatchlistEntries { await stocks?.refreshAll() }
            }
        }
    }

    // MARK: - 观察与打戳

    private func observeStores() {
        calendar.$events
            .sink { [weak self] events in
                guard let self else { return }
                self.noteChange(dataset: Self.calendarDataset) {
                    var snapshot: [String: SyncJSON] = [:]
                    for event in events {
                        snapshot[event.id.uuidString.lowercased()] = SyncEngine.payload(for: event)
                    }
                    return snapshot
                }
            }
            .store(in: &cancellables)

        weather.$records
            .sink { [weak self] records in
                guard let self else { return }
                self.noteChange(dataset: Self.weatherLocationsDataset) {
                    var snapshot: [String: SyncJSON] = [:]
                    for record in records {
                        snapshot[String(record.location.id)] = SyncEngine.payload(for: record.location)
                    }
                    return snapshot
                }
            }
            .store(in: &cancellables)

        weather.$dataSource
            .sink { [weak self] source in
                self?.noteSingletonChange(dataset: Self.weatherSourceDataset, value: source.rawValue)
            }
            .store(in: &cancellables)

        stocks.$records
            .sink { [weak self] records in
                guard let self else { return }
                self.noteChange(dataset: Self.watchlistDataset) {
                    var snapshot: [String: SyncJSON] = [:]
                    for record in records {
                        snapshot[record.symbol] = SyncEngine.payload(for: SyncEngine.entry(for: record))
                    }
                    return snapshot
                }
            }
            .store(in: &cancellables)

        stocks.$colorTheme
            .sink { [weak self] theme in
                self?.noteSingletonChange(dataset: Self.colorThemeDataset, value: theme.rawValue)
            }
            .store(in: &cancellables)

        stocks.$dataSource
            .sink { [weak self] source in
                self?.noteSingletonChange(dataset: Self.stockSourceDataset, value: source.rawValue)
            }
            .store(in: &cancellables)

        twoFactor.$accounts
            .sink { [weak self] accounts in
                guard let self else { return }
                self.noteChange(dataset: Self.accountsDataset) {
                    var snapshot: [String: SyncJSON] = [:]
                    for account in accounts {
                        snapshot[account.id.uuidString.lowercased()] = SyncEngine.payload(for: account)
                    }
                    return snapshot
                }
            }
            .store(in: &cancellables)

        // 密钥表有自己的版本号：accounts 的 sink 在 willSet 阶段触发，读不到删除后的账户，
        // 因此密钥墓碑必须等账户集合变更发布完成后再计算。
        twoFactor.$secretsRevision
            .dropFirst()
            .sink { [weak self] _ in
                self?.noteSecretsChange()
            }
            .store(in: &cancellables)
    }

    /// store 变更后的通用处理：新出现或 payload 变化的 id 打「修改」戳，
    /// 消失的 id 落墓碑。引擎自己写回（applyMerged）时只刷新基线，不打戳。
    private func noteChange(dataset key: String, snapshot: () -> [String: SyncJSON]) {
        let current = snapshot()
        guard !isApplying else {
            lastKnown[key] = current
            return
        }
        let previous = lastKnown[key] ?? [:]
        let timestamp = SyncTime.epochSeconds(now())
        for (id, payload) in current where previous[id] != payload {
            meta[key, default: [:]][id] = RecordMeta(
                deviceId: deviceId,
                updatedAt: timestamp,
                deletedAt: nil
            )
        }
        for (id, _) in previous where current[id] == nil {
            // 只对之前存活、这次消失的记录落墓碑；已在墓碑里的保持原时间戳。
            if meta[key]?[id]?.deletedAt == nil {
                meta[key, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: timestamp,
                    deletedAt: timestamp
                )
            }
        }
        lastKnown[key] = current
        persistMeta()
    }

    private func noteSingletonChange(dataset key: String, value: String) {
        noteChange(dataset: key) {
            ["default": .object(["value": .string(value)])]
        }
    }

    /// 密钥没有 @Published 可观察；账户每次变更时顺带全量比对密钥。
    /// 只有开关打开时的变化才会被打戳（协议 §5：关闭状态下密钥不参与同步）。
    private func noteSecretsChange() {
        let current = currentSecrets()
        // 引擎自己应用合并结果时只刷新基线，不打戳（与 noteChange 的 isApplying 语义一致）。
        guard !isApplying else {
            lastKnownSecrets = current
            return
        }
        guard secretsSyncEnabled else {
            lastKnownSecrets = current
            return
        }
        let timestamp = SyncTime.epochSeconds(now())
        for (id, secret) in current where lastKnownSecrets[id] != secret {
            meta[Self.secretsDataset, default: [:]][id] = RecordMeta(
                deviceId: deviceId,
                updatedAt: timestamp,
                deletedAt: nil
            )
        }
        for (id, _) in lastKnownSecrets where current[id] == nil {
            if meta[Self.secretsDataset]?[id]?.deletedAt == nil {
                meta[Self.secretsDataset, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: timestamp,
                    deletedAt: timestamp
                )
            }
        }
        lastKnownSecrets = current
        persistMeta()
    }

    private func currentSecrets() -> [String: String] {
        var values: [String: String] = [:]
        for account in twoFactor.accounts {
            let secret = twoFactor.secret(for: account) ?? ""
            values[account.id.uuidString.lowercased()] = secret
        }
        return values
    }

    // MARK: - 基线与元数据持久化

    /// 启动时建立基线：现存记录若无元数据则按引导规则补一份稳定的时间戳
    ///（优先 createdAt，否则取启动时刻），避免每次构建信封都把全量记录标成「新改」。
    private func establishBaseline() {
        let timestamp = SyncTime.epochSeconds(now())

        var calendarSnapshot: [String: SyncJSON] = [:]
        for event in calendar.events {
            let id = event.id.uuidString.lowercased()
            calendarSnapshot[id] = SyncEngine.payload(for: event)
            if meta[Self.calendarDataset]?[id] == nil {
                meta[Self.calendarDataset, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: SyncTime.epochSeconds(event.createdAt),
                    deletedAt: nil
                )
            }
        }
        lastKnown[Self.calendarDataset] = calendarSnapshot

        var locationSnapshot: [String: SyncJSON] = [:]
        for record in weather.records {
            let id = String(record.location.id)
            locationSnapshot[id] = SyncEngine.payload(for: record.location)
            if meta[Self.weatherLocationsDataset]?[id] == nil {
                meta[Self.weatherLocationsDataset, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: timestamp,
                    deletedAt: nil
                )
            }
        }
        lastKnown[Self.weatherLocationsDataset] = locationSnapshot

        var watchlistSnapshot: [String: SyncJSON] = [:]
        for record in stocks.records {
            watchlistSnapshot[record.symbol] = SyncEngine.payload(for: SyncEngine.entry(for: record))
            if meta[Self.watchlistDataset]?[record.symbol] == nil {
                meta[Self.watchlistDataset, default: [:]][record.symbol] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: timestamp,
                    deletedAt: nil
                )
            }
        }
        lastKnown[Self.watchlistDataset] = watchlistSnapshot

        var accountSnapshot: [String: SyncJSON] = [:]
        for account in twoFactor.accounts {
            let id = account.id.uuidString.lowercased()
            accountSnapshot[id] = SyncEngine.payload(for: account)
            if meta[Self.accountsDataset]?[id] == nil {
                meta[Self.accountsDataset, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: SyncTime.epochSeconds(account.createdAt),
                    deletedAt: nil
                )
            }
        }
        lastKnown[Self.accountsDataset] = accountSnapshot

        seedSingletonBaseline(Self.weatherSourceDataset, value: weather.dataSource.rawValue, timestamp: timestamp)
        seedSingletonBaseline(Self.colorThemeDataset, value: stocks.colorTheme.rawValue, timestamp: timestamp)
        seedSingletonBaseline(Self.stockSourceDataset, value: stocks.dataSource.rawValue, timestamp: timestamp)

        if secretsSyncEnabled {
            snapshotSecretsBaseline()
        } else {
            lastKnownSecrets = currentSecrets()
        }

        persistMeta()
    }

    private func seedSingletonBaseline(_ key: String, value: String, timestamp: Double) {
        lastKnown[key] = ["default": .object(["value": .string(value)])]
        if meta[key]?["default"] == nil {
            meta[key, default: [:]]["default"] = RecordMeta(
                deviceId: deviceId,
                updatedAt: timestamp,
                deletedAt: nil
            )
        }
    }

    /// 打开密钥同步时的基线快照：已有密钥按 createdAt 打引导戳。
    private func snapshotSecretsBaseline() {
        let timestamp = SyncTime.epochSeconds(now())
        lastKnownSecrets = currentSecrets()
        let createdAtByID = Dictionary(
            uniqueKeysWithValues: twoFactor.accounts.map { ($0.id.uuidString.lowercased(), $0.createdAt) }
        )
        for (id, secret) in lastKnownSecrets where !secret.isEmpty {
            if meta[Self.secretsDataset]?[id] == nil {
                let createdAt = createdAtByID[id].map(SyncTime.epochSeconds) ?? timestamp
                meta[Self.secretsDataset, default: [:]][id] = RecordMeta(
                    deviceId: deviceId,
                    updatedAt: createdAt,
                    deletedAt: nil
                )
            }
        }
        persistMeta()
    }

    /// 引擎写回后刷新各 store 的观测基线，避免下一轮把合并结果当成新变更。
    private func refreshBaselines() {
        var calendarSnapshot: [String: SyncJSON] = [:]
        for event in calendar.events {
            calendarSnapshot[event.id.uuidString.lowercased()] = SyncEngine.payload(for: event)
        }
        lastKnown[Self.calendarDataset] = calendarSnapshot

        var locationSnapshot: [String: SyncJSON] = [:]
        for record in weather.records {
            locationSnapshot[String(record.location.id)] = SyncEngine.payload(for: record.location)
        }
        lastKnown[Self.weatherLocationsDataset] = locationSnapshot

        var watchlistSnapshot: [String: SyncJSON] = [:]
        for record in stocks.records {
            watchlistSnapshot[record.symbol] = SyncEngine.payload(for: SyncEngine.entry(for: record))
        }
        lastKnown[Self.watchlistDataset] = watchlistSnapshot

        var accountSnapshot: [String: SyncJSON] = [:]
        for account in twoFactor.accounts {
            accountSnapshot[account.id.uuidString.lowercased()] = SyncEngine.payload(for: account)
        }
        lastKnown[Self.accountsDataset] = accountSnapshot

        seedSingletonBaseline(Self.weatherSourceDataset, value: weather.dataSource.rawValue, timestamp: SyncTime.epochSeconds(now()))
        seedSingletonBaseline(Self.colorThemeDataset, value: stocks.colorTheme.rawValue, timestamp: SyncTime.epochSeconds(now()))
        seedSingletonBaseline(Self.stockSourceDataset, value: stocks.dataSource.rawValue, timestamp: SyncTime.epochSeconds(now()))
        lastKnownSecrets = currentSecrets()
    }

    /// 用合并结果的记录元数据整体覆盖旁路元数据（墓碑清理也在这里发生）。
    private func replaceMeta(with envelope: SyncEnvelope, at date: Date) {
        let nowSeconds = SyncTime.epochSeconds(date)
        let cutoff = nowSeconds - SyncTime.tombstoneRetentionSeconds
        var updated: [String: [String: RecordMeta]] = [:]
        for (key, dataset) in envelope.datasets {
            var records: [String: RecordMeta] = [:]
            for record in dataset.records {
                if record.isTombstone && record.updatedAt < cutoff { continue }
                records[record.id] = RecordMeta(
                    deviceId: record.deviceId,
                    updatedAt: record.updatedAt,
                    deletedAt: record.deletedAt
                )
            }
            updated[key] = records
        }
        meta = updated
        persistMeta()
    }

    private func loadMeta() {
        guard let data = defaults.data(forKey: Self.metaStorageKey),
              let stored = try? JSONDecoder().decode([String: [String: RecordMeta]].self, from: data) else {
            return
        }
        meta = stored
    }

    private func persistMeta() {
        guard let data = try? JSONEncoder().encode(meta) else { return }
        defaults.set(data, forKey: Self.metaStorageKey)
    }

    // MARK: - payload 构造与解析（与协议 §5 字段一一对应）

    nonisolated static func payload(for event: LumaCalendarEvent) -> SyncJSON {
        var values: [String: SyncJSON] = [
            "title": .string(event.title),
            "date": .number(SyncTime.epochSeconds(event.date)),
            "createdAt": .number(SyncTime.epochSeconds(event.createdAt)),
        ]
        if let lead = event.reminderLead {
            values["reminderLead"] = .number(Double(lead.rawValue))
        }
        if let recurrence = event.recurrence {
            values["recurrence"] = .string(recurrence.rawValue)
        }
        return .object(values)
    }

    nonisolated static func event(from record: SyncRecord) -> LumaCalendarEvent? {
        guard let object = record.payload.objectValue,
              let title = object["title"]?.stringValue,
              let date = object["date"]?.numberValue,
              let createdAt = object["createdAt"]?.numberValue,
              let id = UUID(uuidString: record.id) else { return nil }
        let lead = object["reminderLead"]?.numberValue
            .flatMap(Int.init)
            .flatMap(CalendarReminderLead.init(rawValue:))
        let recurrence = object["recurrence"]?.stringValue
            .flatMap(CalendarRecurrence.init(rawValue:))
        return LumaCalendarEvent(
            id: id,
            title: title,
            date: SyncTime.date(fromEpochSeconds: date),
            reminderLead: lead,
            createdAt: SyncTime.date(fromEpochSeconds: createdAt),
            recurrence: recurrence
        )
    }

    nonisolated static func payload(for location: WeatherLocation) -> SyncJSON {
        .object([
            "name": .string(location.name),
            "admin1": .string(location.admin1),
            "country": .string(location.country),
            "latitude": .number(location.latitude),
            "longitude": .number(location.longitude),
            "timezone": .string(location.timezone),
        ])
    }

    nonisolated static func location(from record: SyncRecord) -> WeatherLocation? {
        guard let object = record.payload.objectValue,
              let name = object["name"]?.stringValue,
              let admin1 = object["admin1"]?.stringValue,
              let country = object["country"]?.stringValue,
              let latitude = object["latitude"]?.numberValue,
              let longitude = object["longitude"]?.numberValue,
              let timezone = object["timezone"]?.stringValue,
              let id = Int(record.id) else { return nil }
        return WeatherLocation(
            id: id,
            name: name,
            admin1: admin1,
            country: country,
            latitude: latitude,
            longitude: longitude,
            timezone: timezone
        )
    }

    nonisolated static func entry(for snapshot: StockSnapshot) -> StockWatchlistEntry {
        StockWatchlistEntry(
            symbol: snapshot.symbol,
            providerCode: snapshot.providerCode,
            name: snapshot.name,
            marketName: snapshot.marketName,
            currency: snapshot.currency
        )
    }

    nonisolated static func payload(for entry: StockWatchlistEntry) -> SyncJSON {
        .object([
            "providerCode": .string(entry.providerCode),
            "name": .string(entry.name),
            "marketName": .string(entry.marketName),
            "currency": .string(entry.currency),
        ])
    }

    nonisolated static func entry(from record: SyncRecord) -> StockWatchlistEntry? {
        guard let object = record.payload.objectValue,
              let providerCode = object["providerCode"]?.stringValue,
              let name = object["name"]?.stringValue,
              let marketName = object["marketName"]?.stringValue,
              let currency = object["currency"]?.stringValue else { return nil }
        return StockWatchlistEntry(
            symbol: record.id,
            providerCode: providerCode,
            name: name,
            marketName: marketName,
            currency: currency
        )
    }

    nonisolated static func payload(for account: TwoFactorAccount) -> SyncJSON {
        .object([
            "issuer": .string(account.issuer),
            "name": .string(account.name),
            "algorithm": .string(account.algorithm.rawValue),
            "digits": .number(Double(account.digits)),
            "period": .number(Double(account.period)),
            "createdAt": .number(SyncTime.epochSeconds(account.createdAt)),
        ])
    }

    nonisolated static func account(from record: SyncRecord) -> TwoFactorAccount? {
        guard let object = record.payload.objectValue,
              let issuer = object["issuer"]?.stringValue,
              let name = object["name"]?.stringValue,
              let algorithmRaw = object["algorithm"]?.stringValue,
              let digits = object["digits"]?.numberValue,
              let period = object["period"]?.numberValue,
              let createdAt = object["createdAt"]?.numberValue,
              let id = UUID(uuidString: record.id),
              let algorithm = TOTPAlgorithm(rawValue: algorithmRaw) else { return nil }
        return TwoFactorAccount(
            id: id,
            issuer: issuer,
            name: name,
            algorithm: algorithm,
            digits: Int(digits),
            period: Int(period),
            createdAt: SyncTime.date(fromEpochSeconds: createdAt)
        )
    }

    nonisolated static var appVersion: String {
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
        return version.isEmpty ? "dev" : version
    }
}
