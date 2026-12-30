import Foundation
import Testing

@testable import Luma

/// 设置页「已配对设备」在线状态：复用传输端点缓存的 24h TTL 语义。
@MainActor
@Suite
struct SyncSettingsOnlineStatusTests {
    private struct Fixture {
        let suiteName: String
        let defaults: UserDefaults
        let directory: URL

        init() {
            suiteName = "app.luma.sync-settings-online-tests." + UUID().uuidString
            defaults = UserDefaults(suiteName: suiteName)!
            defaults.removePersistentDomain(forName: suiteName)
            directory = FileManager.default.temporaryDirectory
                .appendingPathComponent("luma-sync-settings-online-tests-\(UUID().uuidString)")
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }

        func dispose() {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: directory)
        }

        @MainActor
        func makeModel(
            registry: SyncDeviceRegistry,
            transfer: TransferManager
        ) -> SyncSettingsModel {
            let stocks = StockStore(defaults: defaults)
            let weather = WeatherStore(defaults: defaults)
            let calendar = CalendarEventStore(
                defaults: defaults,
                scheduler: InactiveOnlineTestScheduler(),
                storageDirectory: directory
            )
            let twoFactor = TwoFactorStore(defaults: defaults, secrets: InMemoryTwoFactorSecretStore())
            let engine = SyncEngine(
                defaults: defaults,
                calendar: calendar,
                weather: weather,
                stocks: stocks,
                twoFactor: twoFactor
            )
            let server = SyncServer(engine: engine, registry: registry)
            return SyncSettingsModel(
                engine: engine,
                server: server,
                registry: registry,
                transfer: transfer,
                defaults: defaults
            )
        }

        @MainActor
        func makeTransfer(registry: SyncDeviceRegistry) -> TransferManager {
            TransferManager(
                defaults: defaults,
                registry: registry,
                macDeviceId: Self.macId,
                destination: { directory },
                notifier: { _, _ in }
            )
        }

        private static let macId = "aaaaaaaa-0000-0000-0000-000000000001"
    }

    private static let androidId = "bbbbbbbb-0000-0000-0000-000000000002"
    private static let device = SyncPairedDevice(
        deviceId: androidId,
        deviceName: "Pixel",
        platform: "android",
        token: "test-token",
        key: Data((0..<32).map { UInt8($0) }),
        grantedAt: Date()
    )

    @Test
    func freshEndpointMarksPairedDeviceOnline() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let registry = FixedOnlineTestRegistry(devices: [Self.device])
        let transfer = fixture.makeTransfer(registry: registry)
        transfer.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678)
        let model = fixture.makeModel(registry: registry, transfer: transfer)

        #expect(model.isOnline(Self.device))
        #expect(model.onlineDeviceIds == [Self.androidId])
        #expect(model.diagnosticSummary.contains("online"))
    }

    @Test
    func staleEndpointMarksPairedDeviceOffline() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let stale = Date().addingTimeInterval(-(TransferLimits.endpointFreshnessSeconds + 60))
        let endpoints = [
            Self.androidId: TransferDeviceEndpoint(
                ip: "192.168.1.23",
                port: 45678,
                updatedAt: stale,
                source: TransferEndpointSource.sync
            )
        ]
        fixture.defaults.set(
            try JSONEncoder().encode(endpoints),
            forKey: TransferManager.syncEndpointsStorageKey
        )
        let registry = FixedOnlineTestRegistry(devices: [Self.device])
        let transfer = fixture.makeTransfer(registry: registry)
        let model = fixture.makeModel(registry: registry, transfer: transfer)

        #expect(!model.isOnline(Self.device))
        #expect(model.onlineDeviceIds.isEmpty)
        #expect(model.diagnosticSummary.contains("offline"))
    }

    @Test
    func onlineStatusRefreshesWhenTransferEndpointsChange() async {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let registry = FixedOnlineTestRegistry(devices: [Self.device])
        let transfer = fixture.makeTransfer(registry: registry)
        let model = fixture.makeModel(registry: registry, transfer: transfer)
        #expect(!model.isOnline(Self.device))

        transfer.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678)
        for _ in 0..<20 where !model.isOnline(Self.device) {
            await Task.yield()
        }
        #expect(model.isOnline(Self.device))
    }
}

private final class FixedOnlineTestRegistry: SyncDeviceRegistry {
    private let stored: [SyncPairedDevice]

    init(devices: [SyncPairedDevice]) {
        stored = devices
    }

    override func devices() -> [SyncPairedDevice] {
        stored
    }
}

private final class InactiveOnlineTestScheduler: CalendarReminderScheduling {
    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        completion(.notDetermined)
    }

    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        completion(.notDetermined)
    }

    func schedule(_ reminder: CalendarScheduledReminder) {}

    func cancel(eventIDs: [UUID]) {}

    func cancelAll() {}
}
