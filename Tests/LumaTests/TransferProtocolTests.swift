import CryptoKit
import Foundation
import Testing

@testable import Luma

/// 文件传输协议（docs/transfer-protocol.md）的 Mac 端行为测试。
/// `TransferManager` 是 @MainActor，整个测试套件随之隔离。
@MainActor
@Suite
struct TransferProtocolTests {
    private struct Fixture {
        let defaults: UserDefaults
        let name: String
        let directory: URL

        init() {
            name = "app.luma.transfer-tests." + UUID().uuidString
            defaults = UserDefaults(suiteName: name)!
            defaults.removePersistentDomain(forName: name)
            directory = FileManager.default.temporaryDirectory
                .appendingPathComponent("luma-transfer-tests-\(UUID().uuidString)")
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }

        func dispose() {
            defaults.removePersistentDomain(forName: name)
            try? FileManager.default.removeItem(at: directory)
        }
    }

    private static let device = SyncPairedDevice(
        deviceId: "bbbbbbbb-0000-0000-0000-000000000002",
        deviceName: "Pixel",
        platform: "android",
        token: "test-token",
        key: Data((0..<32).map { UInt8($0) }),
        grantedAt: Date()
    )

    private func makeManager(_ fixture: Fixture) -> TransferManager {
        TransferManager(
            defaults: fixture.defaults,
            registry: InMemorySyncDeviceRegistry(device: Self.device),
            macDeviceId: "aaaaaaaa-0000-0000-0000-000000000001",
            destination: { fixture.directory },
            notifier: { _, _ in }
        )
    }

    private func announce(
        _ manager: TransferManager,
        metadata: TransferMetadata
    ) async -> SyncTransferResponse {
        let plaintext = (try? JSONEncoder().encode(metadata)) ?? Data()
        return await manager.handle(
            request: SyncTransferRequest(path: "/v1/transfer/announce", query: [:], plaintext: plaintext),
            device: Self.device
        )
    }

    private func chunk(
        _ manager: TransferManager,
        sid: String,
        seq: Int,
        payload: Data
    ) async -> SyncTransferResponse {
        await manager.handle(
            request: SyncTransferRequest(
                path: "/v1/transfer/chunk",
                query: ["sid": sid, "seq": String(seq)],
                plaintext: payload
            ),
            device: Self.device
        )
    }

    private func finish(
        _ manager: TransferManager,
        sid: String
    ) async -> SyncTransferResponse {
        await manager.handle(
            request: SyncTransferRequest(
                path: "/v1/transfer/finish",
                query: ["sid": sid],
                plaintext: Data("{}".utf8)
            ),
            device: Self.device
        )
    }

    private func makeMetadata(id: String = UUID().uuidString.lowercased(), content: Data, name: String = "测试 文件.txt") -> TransferMetadata {
        TransferMetadata(
            id: id,
            kind: "file",
            name: name,
            size: Double(content.count),
            mime: "text/plain",
            sha256: Data(SHA256.hash(data: content)).map { String(format: "%02x", $0) }.joined()
        )
    }

    // MARK: - 完整收包

    @Test
    func receiveHappyPathWritesDedupedFile() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let content = Data("luma transfer 测试内容".utf8)
        let metadata = makeMetadata(content: content)
        let announceResponse = await announce(manager, metadata: metadata)
        #expect(announceResponse.status == 200)

        let chunkResponse = await chunk(manager, sid: metadata.id, seq: 0, payload: content)
        #expect(chunkResponse.status == 200)

        let finishResponse = await finish(manager, sid: metadata.id)
        #expect(finishResponse.status == 200)

        let saved = fixture.directory.appendingPathComponent("测试 文件.txt")
        #expect(FileManager.default.fileExists(atPath: saved.path))
        #expect(try Data(contentsOf: saved) == content)

        // 同名再来一份：去重成 (2)。
        let second = makeMetadata(content: content)
        let secondAnnounce = await announce(manager, metadata: second)
        #expect(secondAnnounce.status == 200)
        _ = await chunk(manager, sid: second.id, seq: 0, payload: content)
        let secondFinish = await finish(manager, sid: second.id)
        #expect(secondFinish.status == 200)
        #expect(FileManager.default.fileExists(atPath: fixture.directory.appendingPathComponent("测试 文件 (2).txt").path))

        // 记录两条收到的。
        #expect(manager.records.filter { $0.direction == "received" }.count == 2)
    }

    @Test
    func outOfOrderChunkAbandonsSession() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let content = Data(repeating: 0x41, count: 3)
        let metadata = makeMetadata(content: content)
        _ = await announce(manager, metadata: metadata)

        let bad = await chunk(manager, sid: metadata.id, seq: 1, payload: content)
        #expect(bad.status == 400)

        // 会话已作废：补发 seq=0 也不认识了。
        let retry = await chunk(manager, sid: metadata.id, seq: 0, payload: content)
        #expect(retry.status == 400)
        let finishResponse = await finish(manager, sid: metadata.id)
        #expect(finishResponse.status == 400)
        #expect(!FileManager.default.fileExists(
            atPath: fixture.directory.appendingPathComponent(".tmp-\(metadata.id)").path
        ))
    }

    @Test
    func finishWithWrongChecksumFails() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let content = Data("abc".utf8)
        let metadata = makeMetadata(content: Data("xyz".utf8), name: "wrong.txt")
        _ = await announce(manager, metadata: metadata)
        _ = await chunk(manager, sid: metadata.id, seq: 0, payload: content)
        let response = await finish(manager, sid: metadata.id)
        #expect(response.status == 410)
        #expect(!FileManager.default.fileExists(atPath: fixture.directory.appendingPathComponent("wrong.txt").path))
        #expect(manager.records.filter { $0.direction == "received" }.isEmpty)
    }

    @Test
    func receivingDisabledRejectsAnnounce() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)
        manager.isReceivingEnabled = false

        let content = Data("abc".utf8)
        let response = await announce(manager, metadata: makeMetadata(content: content))
        #expect(response.status == 200)
        let body = try JSONDecoder().decode(AnnounceBody.self, from: response.plaintext)
        #expect(body.accepted == false)
    }

    @Test
    func oversizeMetadataIsRejected() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let metadata = TransferMetadata(
            id: UUID().uuidString.lowercased(),
            kind: "file",
            name: "huge.bin",
            size: TransferLimits.maximumBytes + 1,
            mime: "application/octet-stream",
            sha256: "00"
        )
        let response = await announce(manager, metadata: metadata)
        let body = try JSONDecoder().decode(AnnounceBody.self, from: response.plaintext)
        #expect(body.accepted == false)
    }

    @Test
    func announceIsIdempotent() async throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let content = Data("12345".utf8)
        let metadata = makeMetadata(content: content)
        let first = try JSONDecoder().decode(AnnounceBody.self, from: await announce(manager, metadata: metadata).plaintext)
        let second = try JSONDecoder().decode(AnnounceBody.self, from: await announce(manager, metadata: metadata).plaintext)
        #expect(first.accepted && second.accepted)
    }

    // MARK: - 端点

    @Test
    func deviceEndpointRoundTrip() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        manager.noteDeviceEndpoint(deviceId: Self.device.deviceId, ip: "192.168.1.23", port: 45678)
        let targets = manager.sendTargets
        #expect(targets.count == 1)
        #expect(targets.first?.endpoint?.ip == "192.168.1.23")
        #expect(targets.first?.endpoint?.port == 45678)
        #expect(targets.first?.isOnline == true)

        // 持久化后重建仍能读到端点。
        let reloaded = TransferManager(
            defaults: fixture.defaults,
            registry: InMemorySyncDeviceRegistry(device: Self.device),
            macDeviceId: "aaaaaaaa-0000-0000-0000-000000000001",
            destination: { fixture.directory },
            notifier: { _, _ in }
        )
        #expect(reloaded.sendTargets.first?.endpoint?.ip == "192.168.1.23")
    }

    // MARK: - 净化与去重

    @Test
    func sanitizationRules() {
        #expect(TransferNaming.sanitized("normal.txt") == "normal.txt")
        #expect(TransferNaming.sanitized("a/b:c.txt") == "a-b-c.txt")
        #expect(TransferNaming.sanitized("  图 片 .png  ") == "图 片 .png")
        #expect(TransferNaming.sanitized("") == "unnamed")
        #expect(TransferNaming.sanitized("line\nbreak.txt") == "linebreak.txt")
        let long = String(repeating: "长", count: 300)
        #expect(TransferNaming.sanitized(long).count == TransferLimits.maximumNameLength)
    }

    @Test
    func dedupeNamingSequence() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("luma-naming-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }

        let first = TransferNaming.uniqueDestination(directory: directory, fileName: "a.txt")
        try Data("1".utf8).write(to: first)
        let second = TransferNaming.uniqueDestination(directory: directory, fileName: "a.txt")
        try Data("2".utf8).write(to: second)
        let third = TransferNaming.uniqueDestination(directory: directory, fileName: "a.txt")

        #expect(second.lastPathComponent == "a (2).txt")
        #expect(third.lastPathComponent == "a (3).txt")
    }

    // MARK: - 分块加密

    @Test
    func chunkAEADBindsWithSequenceInAAD() throws {
        let key = SyncCrypto.deriveAeadKey(
            pairingKey: Self.device.key,
            macDeviceId: "aaaaaaaa-0000-0000-0000-000000000001",
            androidDeviceId: Self.device.deviceId
        )
        let payload = Data("chunk-bytes".utf8)

        // AAD 含 seq：seq=3 封的包不能用 seq=4 的 AAD 打开（协议 §2）。
        let sealed = try SyncCrypto.seal(payload, key: key, path: "/v1/transfer/chunk?sid=x&seq=3")
        #expect(SyncCrypto.open(nonce: sealed.nonce, ciphertext: sealed.ciphertext, key: key, path: "/v1/transfer/chunk?sid=x&seq=3") == payload)
        #expect(SyncCrypto.open(nonce: sealed.nonce, ciphertext: sealed.ciphertext, key: key, path: "/v1/transfer/chunk?sid=x&seq=4") == nil)
        #expect(SyncCrypto.open(nonce: sealed.nonce, ciphertext: sealed.ciphertext, key: key, path: "/v1/transfer/chunk?sid=y&seq=3") == nil)
    }

    // MARK: - SHA-256 流式

    @Test
    func streamingSHA256MatchesDigest() {
        let hasher = StreamingSHA256()
        let payload = Data("luma-transfer-sha".utf8)
        hasher.update(payload)
        let expected = Data(SHA256.hash(data: payload)).map { String(format: "%02x", $0) }.joined()
        #expect(hasher.finalHex() == expected)

        // 分多次 update 等价。
        let chunked = StreamingSHA256()
        chunked.update(payload.prefix(4))
        chunked.update(payload.suffix(payload.count - 4))
        #expect(chunked.finalHex() == expected)
    }

    private struct AnnounceBody: Codable {
        let accepted: Bool
        let reason: String?
    }
}

/// 测试用注册表：固定返回一台设备，不碰钥匙串。
private final class InMemorySyncDeviceRegistry: SyncDeviceRegistry {
    private let device: SyncPairedDevice

    init(device: SyncPairedDevice) {
        self.device = device
    }

    override func devices() -> [SyncPairedDevice] {
        [device]
    }
}
