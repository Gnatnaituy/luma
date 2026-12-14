import CryptoKit
import Foundation
import Testing

@testable import Luma

/// Mac→Android 发送端点在 announce 阶段的回退行为（docs/transfer-protocol.md §1/§3）。
///
/// 通过注入 `TransferHTTPTransport` 模拟 Android 端传输服务：不发真实网络请求，
/// 但请求体与响应体按真实协议加解密（AAD = 请求目标含查询串），因此还能验证：
/// 候选顺序、仅网络错误换端点、announce 接受后 chunk/finish 固定端点、成功后刷新来源。
@MainActor
@Suite
struct TransferSendFallbackTests {
    private struct Fixture {
        let defaults: UserDefaults
        let name: String
        let directory: URL

        init() {
            name = "app.luma.fallback-tests." + UUID().uuidString
            defaults = UserDefaults(suiteName: name)!
            defaults.removePersistentDomain(forName: name)
            directory = FileManager.default.temporaryDirectory
                .appendingPathComponent("luma-fallback-tests-\(UUID().uuidString)")
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }

        func dispose() {
            defaults.removePersistentDomain(forName: name)
            try? FileManager.default.removeItem(at: directory)
        }
    }

    private static let macId = "aaaaaaaa-0000-0000-0000-000000000001"
    private static let androidId = "bbbbbbbb-0000-0000-0000-000000000002"

    private static let device = SyncPairedDevice(
        deviceId: androidId,
        deviceName: "Pixel",
        platform: "android",
        token: "test-token",
        key: Data((0..<32).map { UInt8($0) }),
        grantedAt: Date()
    )

    private static let discoveryBase = "http://192.168.1.23:45678"
    private static let syncBase = "http://192.168.1.50:30000"

    private func makeManager(_ fixture: Fixture, server: FakeTransferServer) -> TransferManager {
        TransferManager(
            defaults: fixture.defaults,
            registry: FallbackTestDeviceRegistry(device: Self.device),
            macDeviceId: Self.macId,
            destination: { fixture.directory },
            notifier: { _, _ in },
            transport: { request in try await server.handle(request) }
        )
    }

    /// 同步缓存 + 发现端点共存：discovery 主端点，sync 回退端点。
    private func seedDiscoveryAndSync(_ manager: TransferManager) -> TransferManager.SendTarget? {
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.50", port: 30000)
        _ = manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678)
        return manager.sendTargets.first
    }

    private func seedEndpoints(
        _ fixture: Fixture,
        sync: TransferDeviceEndpoint?,
        discovery: TransferDeviceEndpoint?
    ) throws {
        var syncMap: [String: TransferDeviceEndpoint] = [:]
        if let sync { syncMap[Self.androidId] = sync }
        var discoveryMap: [String: TransferDeviceEndpoint] = [:]
        if let discovery { discoveryMap[Self.androidId] = discovery }
        fixture.defaults.set(try JSONEncoder().encode(syncMap), forKey: TransferManager.syncEndpointsStorageKey)
        fixture.defaults.set(try JSONEncoder().encode(discoveryMap), forKey: TransferManager.discoveryEndpointsStorageKey)
    }

    // MARK: 回退成功

    @Test
    func announceNetworkErrorFallsBackToSyncAndPinsChosenEndpoint() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            networkErrorBases: [Self.discoveryBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))
        #expect(target.endpoint?.source == "discovery")
        #expect(target.fallbackEndpoint?.source == "sync")
        let syncUpdatedBefore = try #require(target.fallbackEndpoint?.updatedAt)

        let sent = await manager.send(text: "hello fallback", to: target)
        #expect(sent)

        // 主端点只试了一次 announce（网络错误），随后 announce/chunk/finish 全部固定在 sync 回退端点。
        let attempts = await server.attempts
        #expect(attempts == [
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "chunk"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "finish"),
        ])

        // 假服务端真实解密了 announce 与 chunk，载荷完整。
        let announced = await server.announcedMetadata
        let metadata = try #require(announced)
        #expect(metadata.kind == "text")
        #expect(metadata.name.hasPrefix("text-"))
        let chunks = await server.receivedChunks
        let payload = chunks.reduce(into: Data()) { $0.append($1) }
        #expect(payload == Data("hello fallback".utf8))

        let record = try #require(manager.records.first)
        #expect(record.direction == "sent")
        #expect(record.status == "done")
        #expect(record.peer == "Pixel")
        #expect(record.path == "/sdcard/Download/received")

        // 成功用的是 sync 端点：source 保持 sync 并刷新 updatedAt；发现端点仍在。
        let after = try #require(manager.sendTargets.first)
        #expect(after.endpoint?.source == "discovery")
        #expect(after.fallbackEndpoint?.source == "sync")
        #expect(after.fallbackEndpoint?.port == 30000)
        let syncUpdatedAfter = try #require(after.fallbackEndpoint?.updatedAt)
        #expect(syncUpdatedAfter >= syncUpdatedBefore)
    }

    @Test
    func announceFallsBackFromSyncPrimaryToDiscoveryFallback() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let now = Date()
        // discovery 已过期（超过 24h TTL）→ 主端点回落到 sync，过期 discovery 作为回退候选。
        let stale = now.addingTimeInterval(-(TransferLimits.endpointFreshnessSeconds + 60))
        try seedEndpoints(
            fixture,
            sync: TransferDeviceEndpoint(ip: "192.168.1.50", port: 30000, updatedAt: now, source: "sync"),
            discovery: TransferDeviceEndpoint(ip: "192.168.1.23", port: 45678, updatedAt: stale, source: "discovery")
        )
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            networkErrorBases: [Self.syncBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(manager.sendTargets.first)
        #expect(target.endpoint?.source == "sync")
        #expect(target.fallbackEndpoint?.source == "discovery")
        #expect(target.candidateEndpoints.map(\.source) == ["sync", "discovery"])

        let sent = await manager.send(text: "reverse fallback", to: target)
        #expect(sent)

        let attempts = await server.attempts
        #expect(attempts == [
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "chunk"),
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "finish"),
        ])

        // 回退到 discovery 成功：discovery updatedAt 被刷新（重新新鲜），source 保持 discovery。
        let after = try #require(manager.sendTargets.first)
        #expect(after.endpoint?.source == "discovery")
        #expect(after.endpoint?.port == 45678)
        #expect(after.isOnline == true)
        #expect(after.fallbackEndpoint?.source == "sync")
    }

    // MARK: 不换端点的情况

    @Test
    func announceUnauthorizedHTTPDoesNotFallback() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            httpErrors: [Self.discoveryBase: 401]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "no fallback on 401", to: target)
        #expect(!sent)

        // 401 不是网络错误：只发了一次 announce 到主端点，没有换到 sync。
        let attempts = await server.attempts
        #expect(attempts == [FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce")])
        let record = try #require(manager.records.first)
        #expect(record.direction == "sent")
        #expect(record.status == "failed")
        let errorMessage = manager.sendTasks.first?.errorMessage
        #expect(errorMessage?.contains("HTTP 401") == true)
        // 失败不刷新/不改写端点。
        let after = try #require(manager.sendTargets.first)
        #expect(after.endpoint?.source == "discovery")
        #expect(after.fallbackEndpoint?.source == "sync")
    }

    @Test
    func announceMalformedJSONResponseDoesNotFallback() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            malformedJSONBases: [Self.discoveryBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "bad json", to: target)
        #expect(!sent)
        let attempts = await server.attempts
        #expect(attempts == [FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce")])
        #expect(manager.records.first?.status == "failed")
        #expect(manager.sendTasks.first?.errorMessage != nil)
    }

    @Test
    func announceMalformedCiphertextResponseDoesNotFallback() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            malformedCiphertextBases: [Self.discoveryBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "bad ciphertext", to: target)
        #expect(!sent)
        // 校验失败（解密/解析失败）不换端点。
        let attempts = await server.attempts
        #expect(attempts == [FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce")])
        #expect(manager.records.first?.status == "failed")
        let errorMessage = manager.sendTasks.first?.errorMessage
        #expect(errorMessage?.contains("malformed response") == true)
    }

    @Test
    func announceRejectedByReceiverDoesNotFallback() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            rejectedAnnounceBases: [Self.discoveryBase: "receiving disabled"]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "rejected", to: target)
        #expect(!sent)
        // 应用层拒绝（accepted=false）是协议拒绝，不换端点。
        let attempts = await server.attempts
        #expect(attempts == [FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce")])
        #expect(manager.records.first?.status == "failed")
        let errorMessage = manager.sendTasks.first?.errorMessage
        #expect(errorMessage?.contains("receiving disabled") == true)
    }

    @Test
    func chunkNetworkErrorDoesNotSwitchToFallbackEndpoint() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        // announce 在主端点成功，chunk 才断网：此时已接受，不可换地址重试。
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            chunkNetworkErrorBases: [Self.discoveryBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "chunk fails", to: target)
        #expect(!sent)
        let attempts = await server.attempts
        #expect(attempts == [
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "chunk"),
        ])
        // 没有向回退端点发任何请求。
        #expect(attempts.allSatisfy { $0.base == Self.discoveryBase })
        let record = try #require(manager.records.first)
        #expect(record.status == "failed")
        #expect(manager.sendTasks.first?.errorMessage != nil)
        // 失败不刷新端点。
        let after = try #require(manager.sendTargets.first)
        #expect(after.endpoint?.source == "discovery")
        #expect(after.fallbackEndpoint?.source == "sync")
    }

    @Test
    func allCandidatesNetworkFailureReportsFailureWithoutChunks() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(
            device: Self.device,
            macDeviceId: Self.macId,
            networkErrorBases: [Self.discoveryBase, Self.syncBase]
        )
        let manager = makeManager(fixture, server: server)
        let target = try #require(seedDiscoveryAndSync(manager))

        let sent = await manager.send(text: "nobody home", to: target)
        #expect(!sent)
        let attempts = await server.attempts
        // 只尝试两个候选的 announce，没有 chunk/finish。
        #expect(attempts == [
            FakeTransferServer.Attempt(base: Self.discoveryBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "announce"),
        ])
        let record = try #require(manager.records.first)
        #expect(record.direction == "sent")
        #expect(record.status == "failed")
        let errorMessage = manager.sendTasks.first?.errorMessage
        #expect(errorMessage != nil)
    }

    // MARK: 单端点 / 无端点

    @Test
    func syncOnlySendUsesSyncEndpointAndKeepsSource() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(device: Self.device, macDeviceId: Self.macId)
        let manager = makeManager(fixture, server: server)
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.50", port: 30000)
        let target = try #require(manager.sendTargets.first)
        #expect(target.endpoint?.source == "sync")
        #expect(target.fallbackEndpoint == nil)
        let before = try #require(target.endpoint?.updatedAt)

        let sent = await manager.send(text: "sync only", to: target)
        #expect(sent)
        let attempts = await server.attempts
        #expect(attempts == [
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "announce"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "chunk"),
            FakeTransferServer.Attempt(base: Self.syncBase, phase: "finish"),
        ])
        let after = try #require(manager.sendTargets.first)
        #expect(after.endpoint?.source == "sync")
        #expect(after.endpoint?.ip == "192.168.1.50")
        let afterUpdated = try #require(after.endpoint?.updatedAt)
        #expect(afterUpdated >= before)
        #expect(manager.records.first?.status == "done")
    }

    @Test
    func missingEndpointFailsWithoutTouchingTransport() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let server = FakeTransferServer(device: Self.device, macDeviceId: Self.macId)
        let manager = makeManager(fixture, server: server)
        let target = try #require(manager.sendTargets.first)
        #expect(target.endpoint == nil)
        #expect(target.fallbackEndpoint == nil)

        let sent = await manager.send(text: "no endpoint", to: target)
        #expect(!sent)
        let attempts = await server.attempts
        #expect(attempts.isEmpty)
        #expect(manager.records.isEmpty)
        #expect(manager.sendTasks.first?.errorMessage != nil)
    }

    @Test
    func retryableErrorClassification() {
        #expect(TransferManager.isRetryableNetworkError(URLError(.cannotConnectToHost)))
        #expect(TransferManager.isRetryableNetworkError(URLError(.timedOut)))
        #expect(TransferManager.isRetryableNetworkError(URLError(.networkConnectionLost)))
        #expect(TransferManager.isRetryableNetworkError(URLError(.cannotFindHost)))
        #expect(TransferManager.isRetryableNetworkError(URLError(.notConnectedToInternet)))
        // 取消不是网络故障；协议/校验错误也不该换端点。
        #expect(!TransferManager.isRetryableNetworkError(URLError(.cancelled)))
        #expect(!TransferManager.isRetryableNetworkError(TransferError.rejected("HTTP 401")))
        #expect(!TransferManager.isRetryableNetworkError(TransferError.rejected("malformed response")))
        var decodingError: Error?
        do {
            _ = try JSONDecoder().decode(SyncCryptoBody.self, from: Data("{}".utf8))
        } catch {
            decodingError = error
        }
        if let decodingError {
            #expect(!TransferManager.isRetryableNetworkError(decodingError))
        } else {
            Issue.record("expected decoding to fail for {}")
        }
    }
}

// MARK: - 假 Android 传输服务（协议一致的加解密 + 可注入故障）

private actor FakeTransferServer {
    struct Attempt: Equatable {
        let base: String
        let phase: String
    }

    private struct AnnounceReply: Codable {
        let accepted: Bool
        let reason: String?
    }

    private let device: SyncPairedDevice
    private let macDeviceId: String
    private let networkErrorBases: Set<String>
    private let chunkNetworkErrorBases: Set<String>
    private let httpErrors: [String: Int]
    private let malformedJSONBases: Set<String>
    private let malformedCiphertextBases: Set<String>
    private let rejectedAnnounceBases: [String: String]

    private(set) var attempts: [Attempt] = []
    private(set) var announcedMetadata: TransferMetadata?
    private(set) var receivedChunks: [Data] = []

    init(
        device: SyncPairedDevice,
        macDeviceId: String,
        networkErrorBases: Set<String> = [],
        chunkNetworkErrorBases: Set<String> = [],
        httpErrors: [String: Int] = [:],
        malformedJSONBases: Set<String> = [],
        malformedCiphertextBases: Set<String> = [],
        rejectedAnnounceBases: [String: String] = [:]
    ) {
        self.device = device
        self.macDeviceId = macDeviceId
        self.networkErrorBases = networkErrorBases
        self.chunkNetworkErrorBases = chunkNetworkErrorBases
        self.httpErrors = httpErrors
        self.malformedJSONBases = malformedJSONBases
        self.malformedCiphertextBases = malformedCiphertextBases
        self.rejectedAnnounceBases = rejectedAnnounceBases
    }

    func handle(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        guard let url = request.url else { throw URLError(.badURL) }
        let base = "\(url.scheme ?? "http")://\(url.host ?? ""):\(url.port ?? 80)"
        let phase: String
        switch url.path {
        case "/v1/transfer/announce": phase = "announce"
        case "/v1/transfer/chunk": phase = "chunk"
        case "/v1/transfer/finish": phase = "finish"
        default: phase = url.path
        }
        attempts.append(Attempt(base: base, phase: phase))

        // 网络故障：只在 announce 阶段之外由 chunkNetworkErrorBases 模拟「已接受后断网」。
        if networkErrorBases.contains(base) {
            throw URLError(.cannotConnectToHost)
        }
        if phase == "chunk", chunkNetworkErrorBases.contains(base) {
            throw URLError(.networkConnectionLost)
        }
        if let status = httpErrors[base] {
            return (Data("{}".utf8), Self.response(url: url, status: status))
        }
        if malformedJSONBases.contains(base) {
            return (Data("not-json".utf8), Self.response(url: url, status: 200))
        }
        if malformedCiphertextBases.contains(base) {
            return (Data(#"{"nonce":"AAAA","ciphertext":"AAAA"}"#.utf8), Self.response(url: url, status: 200))
        }
        guard request.value(forHTTPHeaderField: "Authorization") == "Luma \(device.token)" else {
            return (Data("{}".utf8), Self.response(url: url, status: 401))
        }

        let target = url.path + (url.query.map { "?" + $0 } ?? "")
        let key = SyncCrypto.deriveAeadKey(
            pairingKey: device.key,
            macDeviceId: macDeviceId,
            androidDeviceId: device.deviceId
        )
        guard let body = request.httpBody,
              let wire = try? JSONDecoder().decode(SyncCryptoBody.self, from: body),
              let nonce = Data(base64Encoded: wire.nonce),
              let ciphertext = Data(base64Encoded: wire.ciphertext),
              let plaintext = SyncCrypto.open(nonce: nonce, ciphertext: ciphertext, key: key, path: target) else {
            return (Data("{}".utf8), Self.response(url: url, status: 400))
        }

        let responsePlaintext: Data
        switch phase {
        case "announce":
            guard let metadata = try? JSONDecoder().decode(TransferMetadata.self, from: plaintext) else {
                return (Data("{}".utf8), Self.response(url: url, status: 400))
            }
            announcedMetadata = metadata
            if let reason = rejectedAnnounceBases[base] {
                responsePlaintext = (try? JSONEncoder().encode(AnnounceReply(accepted: false, reason: reason)))
                    ?? Data("{}".utf8)
            } else {
                responsePlaintext = (try? JSONEncoder().encode(AnnounceReply(accepted: true, reason: nil)))
                    ?? Data("{}".utf8)
            }
        case "chunk":
            receivedChunks.append(plaintext)
            responsePlaintext = Data(#"{"ok":true}"#.utf8)
        case "finish":
            responsePlaintext = Data(#"{"ok":true,"path":"/sdcard/Download/received"}"#.utf8)
        default:
            responsePlaintext = Data("{}".utf8)
        }

        guard let sealed = try? SyncCrypto.seal(responsePlaintext, key: key, path: target) else {
            return (Data("{}".utf8), Self.response(url: url, status: 500))
        }
        let reply = try? JSONEncoder().encode(SyncCryptoBody(
            nonce: sealed.nonce.base64EncodedString(),
            ciphertext: sealed.ciphertext.base64EncodedString()
        ))
        return (reply ?? Data("{}".utf8), Self.response(url: url, status: 200))
    }

    private static func response(url: URL, status: Int) -> HTTPURLResponse {
        HTTPURLResponse(
            url: url,
            statusCode: status,
            httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": "application/json"]
        )!
    }
}

/// 测试用注册表：固定返回一台设备，不碰钥匙串。
private final class FallbackTestDeviceRegistry: SyncDeviceRegistry {
    private let device: SyncPairedDevice

    init(device: SyncPairedDevice) {
        self.device = device
    }

    override func devices() -> [SyncPairedDevice] {
        [device]
    }
}
