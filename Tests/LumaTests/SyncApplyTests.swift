import Combine
import Foundation
import Testing

@testable import Luma

/// 同步应用路径的回归测试：合并赢家的 payload 要真正落到本地 store，
/// 删除账户时密钥墓碑要在账户集合发布之后才计算。
@Suite
@MainActor
struct SyncApplyTests {
    private func makeDefaults() -> (UserDefaults, String) {
        let suite = "app.luma.sync-apply-tests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return (defaults, suite)
    }

    @Test
    func weatherApplyUpdatesMetadataAndKeepsSnapshot() {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let location = WeatherLocation(
            id: 1_793_238,
            name: "上海",
            admin1: "Shanghai",
            country: "China",
            latitude: 31.2304,
            longitude: 121.4737,
            timezone: "Asia/Shanghai"
        )
        let current = CurrentWeather(
            time: "2026-12-12T00:00",
            temperature: 18.5,
            apparentTemperature: 18,
            humidity: 60,
            precipitation: 0,
            weatherCode: 1,
            windSpeed: 2,
            windDirection: 90,
            isDay: true
        )
        let snapshot = WeatherSnapshot(
            location: location,
            current: current,
            hourly: [],
            daily: [],
            fetchedAt: Date(timeIntervalSince1970: 1_000)
        )
        let store = WeatherStore(records: [snapshot], defaults: defaults)
        let renamed = WeatherLocation(
            id: location.id,
            name: "上海市",
            admin1: "Shanghai",
            country: "China",
            latitude: location.latitude,
            longitude: location.longitude,
            timezone: location.timezone
        )

        #expect(store.ensureLocations([renamed]))
        #expect(store.records.count == 1)
        #expect(store.records[0].location.name == "上海市")
        #expect(store.records[0].current == current, "行情快照不应该被同步覆盖")
    }

    @Test
    func watchlistApplyUpdatesMetadataAndKeepsQuote() {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let snapshot = StockSnapshot(
            symbol: "600519.SS",
            providerCode: "sh600519",
            name: "贵州茅台",
            marketName: "上海",
            currency: "CNY",
            price: 1_500,
            change: 10,
            changePercent: 0.67,
            previousClose: 1_490,
            open: 1_495,
            high: 1_510,
            low: 1_490,
            volume: 1_000,
            quoteTime: "20261212000000",
            points: [],
            fetchedAt: Date(timeIntervalSince1970: 1_000)
        )
        let store = StockStore(records: [snapshot], defaults: defaults)
        let renamed = StockWatchlistEntry(
            symbol: snapshot.symbol,
            providerCode: snapshot.providerCode,
            name: "贵州茅台A",
            marketName: snapshot.marketName,
            currency: snapshot.currency
        )

        #expect(store.ensureWatchlist([renamed]))
        #expect(store.records.count == 1)
        #expect(store.records[0].name == "贵州茅台A")
        #expect(store.records[0].price == 1_500, "行情缓存不应该被同步覆盖")
    }

    @Test
    func removingAccountPublishesSecretsAfterAccounts() throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let store = TwoFactorStore(defaults: defaults, secrets: InMemoryTwoFactorSecretStore())
        let draft = TwoFactorAccountDraft(
            issuer: "GitHub",
            name: "alice@example.com",
            secret: "gezd-gnbv gy3tqojq gezdgnbvgy3tqojq",
            algorithm: .sha1,
            digits: 6,
            period: 30
        )
        guard case .added(let account) = store.add(draft) else {
            throw TestFailure("a valid draft must be added")
        }

        var observedRevision: Int?
        var accountIDsAtRevision: [UUID] = []
        let cancellable = store.$secretsRevision.dropFirst().sink { revision in
            observedRevision = revision
            accountIDsAtRevision = store.accounts.map(\.id)
        }

        store.remove(account)

        #expect(observedRevision != nil, "删除密钥应该发布版本号")
        #expect(accountIDsAtRevision.isEmpty, "版本号发布时账户集合必须已经移除该账户")
        withExtendedLifetime(cancellable) {}
    }

    @Test
    func removingAccountWritesSecretsTombstone() throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let calendar = CalendarEventStore(
            defaults: defaults,
            scheduler: InactiveReminderScheduler(),
            storageDirectory: FileManager.default.temporaryDirectory
                .appendingPathComponent("LumaSyncApplyTests-" + UUID().uuidString, isDirectory: true)
        )
        let weather = WeatherStore(records: [], defaults: defaults)
        let stocks = StockStore(records: [], defaults: defaults)
        let twoFactor = TwoFactorStore(defaults: defaults, secrets: InMemoryTwoFactorSecretStore())
        let engine = SyncEngine(
            defaults: defaults,
            calendar: calendar,
            weather: weather,
            stocks: stocks,
            twoFactor: twoFactor
        )
        engine.secretsSyncEnabled = true

        let draft = TwoFactorAccountDraft(
            issuer: "GitHub",
            name: "alice@example.com",
            secret: "gezd-gnbv gy3tqojq gezdgnbvgy3tqojq",
            algorithm: .sha1,
            digits: 6,
            period: 30
        )
        guard case .added(let account) = twoFactor.add(draft) else {
            throw TestFailure("a valid draft must be added")
        }
        twoFactor.remove(account)

        let dataset = engine.buildEnvelope(at: Date()).datasets["twofactor.secrets"]
        let record = dataset?.records.first { $0.id == account.id.uuidString.lowercased() }
        #expect(record?.isTombstone == true, "删除账户必须同时产生密钥墓碑")
    }
}

private final class InactiveReminderScheduler: CalendarReminderScheduling {
    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        completion(.authorized)
    }

    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        completion(.authorized)
    }

    func schedule(_ reminder: CalendarScheduledReminder) {}
    func cancel(eventIDs: [UUID]) {}
    func cancelAll() {}
}
