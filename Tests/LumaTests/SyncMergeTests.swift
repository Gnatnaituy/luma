import Foundation
import Testing

@testable import Luma

/// 共享合并用例：与 Android 端 `MergeEngine` 跑同一组 `docs/fixtures/sync/*.json`。
/// 两端实现都通过全部用例，合并语义才算对齐（协议 §9）。
@Suite
struct SyncMergeTests {
    // MARK: - fixtures

    /// fixture 目录相对测试文件：Tests/LumaTests/ → 仓库根。
    private static let fixturesDirectory = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("docs/fixtures/sync")

    private struct SyncFixture: Codable {
        let name: String
        let local: SyncEnvelope
        let remote: SyncEnvelope
        let merged: SyncEnvelope
    }

    @Test
    func sharedFixtures() throws {
        let urls = try FileManager.default.contentsOfDirectory(
            at: Self.fixturesDirectory,
            includingPropertiesForKeys: nil
        )
        .filter { $0.pathExtension == "json" }
        .sorted { $0.lastPathComponent < $1.lastPathComponent }
        #expect(!urls.isEmpty, "fixtures directory should contain shared cases")

        for url in urls {
            let fixture = try JSONDecoder().decode(SyncFixture.self, from: Data(contentsOf: url))
            // 测试时刻取两端 syncedAt 较新者 + 1 天：墓碑都在保留期内，不被清理影响。
            let now = max(fixture.local.syncedAt, fixture.remote.syncedAt) + 86_400
            let merged = SyncMerge.merge(local: fixture.local, remote: fixture.remote, nowSeconds: now)
            if merged != fixture.merged {
                var differences: [String] = []
                for key in Set(merged.datasets.keys).union(fixture.merged.datasets.keys).sorted() {
                    let mine = Dictionary(uniqueKeysWithValues: (merged.datasets[key]?.records ?? []).map { ($0.id, $0) })
                    let theirs = Dictionary(uniqueKeysWithValues: (fixture.merged.datasets[key]?.records ?? []).map { ($0.id, $0) })
                    for id in Set(mine.keys).union(theirs.keys).sorted() where mine[id] != theirs[id] {
                        differences.append("\(key)/\(id)")
                    }
                }
                Issue.record("\(url.lastPathComponent) [\(fixture.name)] differs at: \(differences.joined(separator: ", "))")
            }
        }
    }

    // MARK: - 合并性质

    @Test
    func mergeIsIdempotent() {
        let local = SyncEnvelope(
            protocolVersion: 1,
            deviceId: "mac",
            deviceName: "Mac",
            platform: "macos",
            appVersion: "1",
            syncedAt: 1_000,
            datasets: [
                "calendar.events": SyncDataset(records: [
                    SyncRecord(
                        id: "e1",
                        deviceId: "mac",
                        updatedAt: 500,
                        deletedAt: nil,
                        payload: .object(["title": .string("本地")])
                    ),
                ]),
            ]
        )
        let remote = SyncEnvelope(
            protocolVersion: 1,
            deviceId: "phone",
            deviceName: "Phone",
            platform: "android",
            appVersion: "1",
            syncedAt: 2_000,
            datasets: [
                "calendar.events": SyncDataset(records: [
                    SyncRecord(
                        id: "e1",
                        deviceId: "phone",
                        updatedAt: 600,
                        deletedAt: nil,
                        payload: .object(["title": .string("远端")])
                    ),
                    SyncRecord(
                        id: "e2",
                        deviceId: "phone",
                        updatedAt: 700,
                        deletedAt: nil,
                        payload: .object(["title": .string("新增")])
                    ),
                ]),
            ]
        )

        let mergedOnce = SyncMerge.merge(local: local, remote: remote, nowSeconds: 100_000)
        let mergedTwice = SyncMerge.merge(local: local, remote: mergedOnce, nowSeconds: 100_000)

        #expect(mergedOnce == mergedTwice, "merge(A, merge(A, B)) == merge(A, B)")
    }

    @Test
    func staleTombstonesArePruned() {
        let oldTombstone = SyncRecord(
            id: "e1",
            deviceId: "mac",
            updatedAt: 1_000,
            deletedAt: 1_000,
            payload: .object([:])
        )
        let freshTombstone = SyncRecord(
            id: "e2",
            deviceId: "mac",
            updatedAt: 900_000,
            deletedAt: 900_000,
            payload: .object([:])
        )
        let envelope = SyncEnvelope(
            protocolVersion: 1,
            deviceId: "mac",
            deviceName: "Mac",
            platform: "macos",
            appVersion: "1",
            syncedAt: 1_000_000,
            datasets: [
                "calendar.events": SyncDataset(records: [oldTombstone, freshTombstone]),
            ]
        )

        let now = 3_000_000.0
        let merged = SyncMerge.merge(local: envelope, remote: SyncEnvelope(
            protocolVersion: 1,
            deviceId: "phone",
            deviceName: "Phone",
            platform: "android",
            appVersion: "1",
            syncedAt: now,
            datasets: [:]
        ), nowSeconds: now)

        let calendar = merged.datasets["calendar.events"]
        #expect(calendar?.records.map(\.id) == ["e2"], "超过保留期的墓碑被清理，新鲜墓碑保留")
    }

    // MARK: - payload 往返（协议 §5 字段一致）

    @Test
    func calendarPayloadRoundTrip() throws {
        let event = LumaCalendarEvent(
            id: UUID(),
            title: "周会",
            date: Date(timeIntervalSince1970: 1_767_000_000),
            reminderLead: .thirtyMinutes,
            createdAt: Date(timeIntervalSince1970: 1_766_000_000)
        )
        let record = SyncRecord(
            id: event.id.uuidString.lowercased(),
            deviceId: "mac",
            updatedAt: 1,
            deletedAt: nil,
            payload: SyncEngine.payload(for: event)
        )
        let decoded = try #require(SyncEngine.event(from: record))
        #expect(decoded == event)
    }

    @Test
    func accountPayloadRoundTrip() throws {
        let account = TwoFactorAccount(
            id: UUID(),
            issuer: "GitHub",
            name: "dev@example.com",
            algorithm: .sha256,
            digits: 8,
            period: 60,
            createdAt: Date(timeIntervalSince1970: 1_766_000_000)
        )
        let record = SyncRecord(
            id: account.id.uuidString.lowercased(),
            deviceId: "mac",
            updatedAt: 1,
            deletedAt: nil,
            payload: SyncEngine.payload(for: account)
        )
        let decoded = try #require(SyncEngine.account(from: record))
        #expect(decoded == account)
    }

    @Test
    func locationAndEntryPayloadRoundTrip() throws {
        let location = WeatherLocation(
            id: 2_038_342,
            name: "上海",
            admin1: "Shanghai",
            country: "China",
            latitude: 31.2304,
            longitude: 121.4737,
            timezone: "Asia/Shanghai"
        )
        let locationRecord = SyncRecord(
            id: "2038342",
            deviceId: "mac",
            updatedAt: 1,
            deletedAt: nil,
            payload: SyncEngine.payload(for: location)
        )
        #expect(try #require(SyncEngine.location(from: locationRecord)) == location)

        let entry = StockWatchlistEntry(
            symbol: "0700.HK",
            providerCode: "hk00700",
            name: "腾讯控股",
            marketName: "香港",
            currency: "HKD"
        )
        let entryRecord = SyncRecord(
            id: "0700.HK",
            deviceId: "mac",
            updatedAt: 1,
            deletedAt: nil,
            payload: SyncEngine.payload(for: entry)
        )
        #expect(try #require(SyncEngine.entry(from: entryRecord)) == entry)
    }
}
