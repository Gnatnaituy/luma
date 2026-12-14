import AppKit
import CommonCrypto
import CryptoKit
import Foundation
import UserNotifications

// MARK: - 模型（docs/transfer-protocol.md §3/§4）

/// announce 的明文体。
struct TransferMetadata: Codable, Equatable {
    let id: String
    let kind: String
    let name: String
    let size: Double
    let mime: String
    let sha256: String
}

/// 双端各自的传输记录（仅 UI 展示用，不同步）。
struct TransferRecord: Codable, Equatable, Identifiable {
    let id: String
    let direction: String
    let kind: String
    let name: String
    let size: Double
    let at: Date
    let path: String
    let peer: String
    let status: String
}

/// 端点来源标记：同步信封缓存（`"sync"`）或 Bonjour 发现（`"discovery"`）。
enum TransferEndpointSource {
    static let sync = "sync"
    static let discovery = "discovery"
}

/// 传输层 HTTP 发送闭包：默认走 `URLSession.shared`；单测可注入假实现模拟
/// 网络错误 / HTTP 错误 / 响应校验失败，不需要真实网络。
typealias TransferHTTPTransport = (URLRequest) async throws -> (Data, HTTPURLResponse)

/// Android 端的最近传输端点：同步信封 transferPort + 同步连接对端地址（source=sync），
/// 或 `_luma._tcp` 发现到的 Android 传输服务地址（source=discovery）。
struct TransferDeviceEndpoint: Codable, Equatable {
    var ip: String
    var port: Int
    var updatedAt: Date
    /// 端点来源：`"sync"` / `"discovery"`。旧版 `luma.transfer.endpoints.v1` JSON
    /// 没有该字段，解码为 nil（按同步缓存处理）。
    var source: String?

    init(ip: String, port: Int, updatedAt: Date, source: String? = nil) {
        self.ip = ip
        self.port = port
        self.updatedAt = updatedAt
        self.source = source
    }

    var isDiscovered: Bool { source == TransferEndpointSource.discovery }
}

// MARK: - 工具

/// 文件流式 SHA-256（CryptoKit 无流式接口，用 CommonCrypto；4 GiB 上限不能整读入内存）。
final class StreamingSHA256 {
    private var context = CC_SHA256_CTX()

    init() {
        CC_SHA256_Init(&context)
    }

    func update(_ data: Data) {
        data.withUnsafeBytes { buffer in
            guard let base = buffer.baseAddress else { return }
            _ = CC_SHA256_Update(&context, base, CC_LONG(data.count))
        }
    }

    /// 摘要的十六进制小写字符串。
    func finalHex() -> String {
        var digest = [UInt8](repeating: 0, count: Int(CC_SHA256_DIGEST_LENGTH))
        _ = CC_SHA256_Final(&digest, &context)
        return digest.map { String(format: "%02x", $0) }.joined()
    }
}

enum TransferLimits {
    static let maximumBytes: Double = 4 * 1024 * 1024 * 1024
    static let chunkBytes = 1024 * 1024
    static let maximumNameLength = 180
    static let endpointFreshnessSeconds: TimeInterval = 24 * 3600
}

enum TransferNaming {
    /// 协议 §4 的文件名净化：去路径分隔符与控制字符，保留 Unicode，空名回退 unnamed。
    static func sanitized(_ raw: String) -> String {
        let cleaned = raw
            .replacingOccurrences(of: "/", with: "-")
            .replacingOccurrences(of: ":", with: "-")
            .filter { !$0.isNewline && !($0.asciiValue.map { $0 < 0x20 } ?? false) }
            .trimmingCharacters(in: .whitespaces)
        let value = cleaned.isEmpty ? "unnamed" : cleaned
        return String(value.prefix(TransferLimits.maximumNameLength))
    }

    /// 目标目录内去重：name → name (2) → name (3)…
    static func uniqueDestination(directory: URL, fileName: String) -> URL {
        let base = directory.appendingPathComponent(fileName)
        guard FileManager.default.fileExists(atPath: base.path) else { return base }
        let ext = base.pathExtension
        let stem = base.deletingPathExtension().lastPathComponent
        for index in 2...Int.max {
            let candidate = ext.isEmpty
                ? "\(stem) (\(index))"
                : "\(stem) (\(index)).\(ext)"
            let url = directory.appendingPathComponent(candidate)
            if !FileManager.default.fileExists(atPath: url.path) {
                return url
            }
        }
        return base
    }
}

// MARK: - 传输管理器

/// 双向文件/文本传输（docs/transfer-protocol.md）。
///
/// - 接收：`SyncServer` 把 `/v1/transfer/*` 解密后的明文交给这里处理，写入
///   `~/Downloads/Luma`，完成后系统通知 + 传输记录；
/// - 发送：对已配对手机用当前端点（ip + 端口）走同样的 announce → chunk → finish
///   流程，分块读文件，不整读入内存。端点优先来自 `_luma._tcp` 发现（Android 传输服务），
///   发现不可用时回退到同步信封缓存的最近端点（`transferPort` + 同步对端地址）。
@MainActor
final class TransferManager: ObservableObject, SyncTransferHandling {
    static let recordsStorageKey = "luma.transfer.records.v1"
    static let receiveToggleStorageKey = "luma.transfer.receive-enabled.v1"
    /// 旧版单一端点 key：现在只作为「当前最佳端点」的降级兼容镜像写入，
    /// 读取时仅在两个新 key 都不存在（首次升级）时用于迁移。
    static let endpointsStorageKey = "luma.transfer.endpoints.v1"
    /// 同步信封缓存的端点（最近成功同步给的 ip + transferPort），发现失败时的回退。
    static let syncEndpointsStorageKey = "luma.transfer.sync-endpoints.v1"
    /// Bonjour 发现的 Android 传输服务端点（`_luma._tcp`，SRV 端口）。
    static let discoveryEndpointsStorageKey = "luma.transfer.discovery-endpoints.v1"

    struct SendTask: Equatable, Identifiable {
        let id: String
        let name: String
        let size: Double
        var confirmedBytes: Double
        var errorMessage: String?
        var isFinished: Bool

        var progress: Double {
            size <= 0 ? 1 : min(max(confirmedBytes / size, 0), 1)
        }
    }

    private struct ReceiveSession {
        let metadata: TransferMetadata
        let temporaryURL: URL
        var writtenBytes: Double
        var nextSeq: Int
    }

    /// 接收开关（默认开）：关掉后 announce 直接拒绝。
    @Published var isReceivingEnabled: Bool {
        didSet {
            guard oldValue != isReceivingEnabled else { return }
            defaults.set(isReceivingEnabled, forKey: Self.receiveToggleStorageKey)
        }
    }
    @Published private(set) var records: [TransferRecord] = []
    @Published private(set) var sendTasks: [SendTask] = []

    private let defaults: UserDefaults
    private let registry: SyncDeviceRegistry
    private let macDeviceId: String
    /// 接收完成通知（测试注入假实现；默认走系统通知中心）。参数：文件名、落盘路径。
    private let notifier: (String, String) -> Void
    /// 接收目的地（测试可注入临时目录；默认 ~/Downloads/Luma）。
    private let destinationProvider: () throws -> URL
    /// 可用磁盘余量（测试可注入；默认读目标卷的 important-usage 容量）。
    private let capacityProvider: (URL) -> Int64?
    /// HTTP 发送实现（测试可注入；默认 URLSession）。
    private let transport: TransferHTTPTransport
    private var sessions: [String: ReceiveSession] = [:]
    /// 两份端点分开保存：发现端点失效后可回退到同步缓存，同步到达时清掉发现条目。
    private var syncEndpoints: [String: TransferDeviceEndpoint] = [:]
    private var discoveredEndpoints: [String: TransferDeviceEndpoint] = [:]
    private var discovery: AndroidEndpointDiscovery?

    init(
        defaults: UserDefaults = .standard,
        registry: SyncDeviceRegistry = SyncDeviceRegistry(),
        macDeviceId: String,
        destination: (() throws -> URL)? = nil,
        notifier: ((String, String) -> Void)? = nil,
        capacity: ((URL) -> Int64?)? = nil,
        transport: TransferHTTPTransport? = nil
    ) {
        self.defaults = defaults
        self.registry = registry
        self.macDeviceId = macDeviceId
        self.notifier = notifier ?? { name, path in Self.postSystemNotification(name: name, path: path) }
        self.transport = transport ?? { request in
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                throw TransferError.rejected("no response")
            }
            return (data, http)
        }
        self.capacityProvider = capacity ?? { directory in
            (try? directory.resourceValues(
                forKeys: [.volumeAvailableCapacityForImportantUsageKey]
            ))?.volumeAvailableCapacityForImportantUsage
        }
        if let destination {
            self.destinationProvider = destination
        } else {
            self.destinationProvider = {
                let directory = FileManager.default.homeDirectoryForCurrentUser
                    .appendingPathComponent("Downloads/Luma")
                try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                return directory
            }
        }
        isReceivingEnabled = defaults.object(forKey: Self.receiveToggleStorageKey) as? Bool ?? true
        if let data = defaults.data(forKey: Self.recordsStorageKey),
           let stored = try? JSONDecoder().decode([TransferRecord].self, from: data) {
            records = stored
        }
        loadEndpoints()
        cleanStaleTemporaryFiles()
    }

    // MARK: - 端点（协议 §1）

    /// Android 每次同步都会带 transferPort；这里记录「该手机此刻的 ip:port」。
    /// 来源标为 `sync`：发现服务消失时不会清掉这份同步缓存。
    /// 同步是更新鲜的权威地址，因此同时清掉该设备的发现条目（避免旧 mDNS 结果压过新端口）。
    func noteDeviceEndpoint(deviceId: String, ip: String, port: Int) {
        guard !ip.isEmpty, (1...65535).contains(port) else { return }
        syncEndpoints[deviceId] = TransferDeviceEndpoint(
            ip: ip,
            port: port,
            updatedAt: Date(),
            source: TransferEndpointSource.sync
        )
        discoveredEndpoints[deviceId] = nil
        persistEndpoints()
        objectWillChange.send()
    }

    /// 记录 Bonjour 发现的 Android 传输服务端点（`_luma._tcp`，端口来自 SRV）。
    /// 只接受钥匙串已配对设备、私网/链路本地等本地网段地址（非回环/非 scoped IPv6）
    /// 与合法端口；未知设备、公网地址、非法端口一律忽略并返回 false。
    /// 发现端点不会清掉同步缓存：发现服务消失后可回退到 sync 端点。
    @discardableResult
    func noteDiscoveredEndpoint(deviceId: String, ip: String, port: Int) -> Bool {
        guard registry.device(matchingDeviceId: deviceId) != nil,
              SyncLocalAddress.isUsableDiscoveredHost(ip),
              (1...65535).contains(port) else { return false }
        discoveredEndpoints[deviceId] = TransferDeviceEndpoint(
            ip: ip,
            port: port,
            updatedAt: Date(),
            source: TransferEndpointSource.discovery
        )
        persistEndpoints()
        objectWillChange.send()
        return true
    }

    /// 发现到的服务消失：只删 discovery 端点；同步缓存原样保留，作为后续发送的回退。
    /// 若提供 ip/port，只有与当前发现端点一致时才删（避免旧服务移除误删新解析到的端点）。
    @discardableResult
    func forgetDiscoveredEndpoint(deviceId: String, ip: String? = nil, port: Int? = nil) -> Bool {
        guard let current = discoveredEndpoints[deviceId] else { return false }
        if let ip, current.ip != ip { return false }
        if let port, current.port != port { return false }
        discoveredEndpoints[deviceId] = nil
        persistEndpoints()
        objectWillChange.send()
        return true
    }

    /// 发送成功后刷新实际使用的那份端点的 `updatedAt`（证明它此刻可达），保持其来源不变：
    /// - 用的是发现端点 → 刷新 discovery 条目；
    /// - 用的是同步端点（含回退成功）→ 刷新 sync 条目，source 保持 `sync`；
    /// - 期间若端点已被更新（ip/port 不一致）则不覆盖。
    private func markEndpointSuccess(deviceId: String, endpoint: TransferDeviceEndpoint) {
        let now = Date()
        var changed = false
        if endpoint.isDiscovered {
            if var current = discoveredEndpoints[deviceId],
               current.ip == endpoint.ip, current.port == endpoint.port {
                current.updatedAt = now
                current.source = TransferEndpointSource.discovery
                discoveredEndpoints[deviceId] = current
                changed = true
            }
        } else if var current = syncEndpoints[deviceId],
                  current.ip == endpoint.ip, current.port == endpoint.port {
            current.updatedAt = now
            current.source = TransferEndpointSource.sync
            syncEndpoints[deviceId] = current
            changed = true
        }
        guard changed else { return }
        persistEndpoints()
        objectWillChange.send()
    }

    // MARK: - 发现生命周期

    /// 启动 `_luma._tcp` 发现：解析已配对 Android 设备的传输服务并刷新端点。
    /// 由 `AppDelegate` 在应用启动时调用；重复调用无副作用。
    func startDiscovery() {
        guard discovery == nil else { return }
        let discovery = AndroidEndpointDiscovery(
            pairedDeviceIds: { [weak self] in
                Set(self?.registry.devices().map(\.deviceId) ?? [])
            },
            onEndpoint: { [weak self] endpoint in
                self?.noteDiscoveredEndpoint(deviceId: endpoint.deviceId, ip: endpoint.ip, port: endpoint.port)
            },
            onEndpointRemoved: { [weak self] endpoint in
                self?.forgetDiscoveredEndpoint(deviceId: endpoint.deviceId, ip: endpoint.ip, port: endpoint.port)
            }
        )
        self.discovery = discovery
        discovery.start()
    }

    /// 停止发现（应用退出时调用）。
    func stopDiscovery() {
        discovery?.stop()
        discovery = nil
    }

    /// 发送目标：已配对手机，附当前主端点、另一来源的回退端点与「24 小时内见过」的在线状态。
    ///
    /// 主端点选择：新鲜的 discovery 端点优先；否则同步缓存（同步是权威地址，即使超过 24h
    /// 仍作为「最近成功端点」保留）；两者都没有时退回发现端点（已过期，在线状态显示离线）。
    /// `fallbackEndpoint` 是另一份里有效且 ip/port 不同的端点，用于 announce 阶段的网络错误回退。
    struct SendTarget: Identifiable, Equatable {
        let deviceId: String
        let deviceName: String
        /// 当前主端点（`source` 标明来自 discovery 还是 sync）。
        let endpoint: TransferDeviceEndpoint?
        /// 另一来源的回退端点（若有效且与 `endpoint` 不同）。
        let fallbackEndpoint: TransferDeviceEndpoint?
        var id: String { deviceId }
        var isOnline: Bool {
            guard let endpoint else { return false }
            return Date().timeIntervalSince(endpoint.updatedAt) < TransferLimits.endpointFreshnessSeconds
        }
        /// announce 阶段按顺序尝试的候选端点（主端点在前，去重）。
        var candidateEndpoints: [TransferDeviceEndpoint] {
            var candidates: [TransferDeviceEndpoint] = []
            if let endpoint { candidates.append(endpoint) }
            if let fallbackEndpoint,
               candidates.allSatisfy({ $0.ip != fallbackEndpoint.ip || $0.port != fallbackEndpoint.port }) {
                candidates.append(fallbackEndpoint)
            }
            return candidates
        }
    }

    var sendTargets: [SendTarget] {
        let now = Date()
        return registry.devices().map { device in
            let resolved = resolvedEndpoints(for: device.deviceId, now: now)
            return SendTarget(
                deviceId: device.deviceId,
                deviceName: device.deviceName,
                endpoint: resolved.primary,
                fallbackEndpoint: resolved.fallback
            )
        }
    }

    /// 选择主端点与回退端点（纯逻辑，便于测试）：
    /// 新鲜 discovery 优先 → sync → 仅有过期 discovery 时退回 discovery。
    private func resolvedEndpoints(
        for deviceId: String,
        now: Date
    ) -> (primary: TransferDeviceEndpoint?, fallback: TransferDeviceEndpoint?) {
        let sync = syncEndpoints[deviceId].flatMap(Self.validEndpoint)
        let discovered = discoveredEndpoints[deviceId].flatMap(Self.validEndpoint)
        let primary: TransferDeviceEndpoint?
        if let discovered, Self.isFresh(discovered, now: now) {
            primary = discovered
        } else if let sync {
            primary = sync
        } else {
            primary = discovered
        }
        guard let primary else { return (nil, nil) }
        let other = primary.isDiscovered ? sync : discovered
        guard let other, other.ip != primary.ip || other.port != primary.port else {
            return (primary, nil)
        }
        return (primary, other)
    }

    private static func validEndpoint(_ endpoint: TransferDeviceEndpoint) -> TransferDeviceEndpoint? {
        guard !endpoint.ip.isEmpty, (1...65535).contains(endpoint.port) else { return nil }
        return endpoint
    }

    private static func isFresh(_ endpoint: TransferDeviceEndpoint, now: Date) -> Bool {
        now.timeIntervalSince(endpoint.updatedAt) < TransferLimits.endpointFreshnessSeconds
    }

    // MARK: - 接收（协议 §3，由 SyncServer 调用）

    func handle(request: SyncTransferRequest, device: SyncPairedDevice) async -> SyncTransferResponse {
        switch request.path {
        case "/v1/transfer/announce":
            return handleAnnounce(request: request, device: device)
        case "/v1/transfer/chunk":
            return handleChunk(request: request, device: device)
        case "/v1/transfer/finish":
            return handleFinish(request: request, device: device)
        default:
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("unknown route"))
        }
    }

    private func handleAnnounce(request: SyncTransferRequest, device: SyncPairedDevice) -> SyncTransferResponse {
        guard let metadata = try? JSONDecoder().decode(TransferMetadata.self, from: request.plaintext),
              UUID(uuidString: metadata.id) != nil,
              metadata.kind == "file" || metadata.kind == "text" else {
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("malformed announce"))
        }
        guard metadata.size >= 0, metadata.size <= TransferLimits.maximumBytes else {
            return respond(accepted: false, reason: "size out of range")
        }
        // 幂等：重复 announce 返回原判定（协议 §3）。
        if sessions[metadata.id] != nil {
            return respond(accepted: true, reason: nil)
        }
        guard isReceivingEnabled else {
            return respond(accepted: false, reason: "receiving disabled")
        }
        do {
            let directory = try destinationDirectory()
            if let available = capacityProvider(directory),
               metadata.size > Double(available) {
                return respond(accepted: false, reason: "not enough disk space")
            }
            let temporary = directory.appendingPathComponent(".tmp-\(metadata.id)")
            FileManager.default.createFile(atPath: temporary.path, contents: nil)
            sessions[metadata.id] = ReceiveSession(
                metadata: metadata,
                temporaryURL: temporary,
                writtenBytes: 0,
                nextSeq: 0
            )
            return respond(accepted: true, reason: nil)
        } catch {
            return respond(accepted: false, reason: "cannot create temporary file")
        }
    }

    private func handleChunk(request: SyncTransferRequest, device: SyncPairedDevice) -> SyncTransferResponse {
        guard let sid = request.query["sid"],
              let rawSeq = request.query["seq"],
              let seq = Int(rawSeq),
              let session = sessions[sid] else {
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("unknown session"))
        }
        guard !request.plaintext.isEmpty,
              request.plaintext.count <= TransferLimits.chunkBytes else {
            abandonSession(sid)
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("bad chunk"))
        }
        guard session.writtenBytes < session.metadata.size else {
            // 尺寸已满足：按协议忽略多余 chunk（不看 seq），等 finish 校验。
            return SyncTransferResponse(status: 200, plaintext: TransferJSON.status)
        }
        guard seq == session.nextSeq else {
            abandonSession(sid)
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("bad chunk"))
        }
        guard Double(request.plaintext.count) <= session.metadata.size - session.writtenBytes else {
            // 分块超过 announce 声明的总长度：作废会话，避免 finish 时静默截断。
            abandonSession(sid)
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("chunk exceeds declared size"))
        }
        do {
            let handle = try FileHandle(forWritingTo: session.temporaryURL)
            defer { try? handle.close() }
            _ = try handle.seekToEnd()
            try handle.write(contentsOf: request.plaintext)
        } catch {
            abandonSession(sid)
            return SyncTransferResponse(status: 500, plaintext: TransferJSON.error("write failed"))
        }
        var updated = session
        updated.writtenBytes += Double(request.plaintext.count)
        updated.nextSeq += 1
        sessions[sid] = updated
        return SyncTransferResponse(status: 200, plaintext: TransferJSON.status)
    }

    private func handleFinish(request: SyncTransferRequest, device: SyncPairedDevice) -> SyncTransferResponse {
        guard let sid = request.query["sid"], let session = sessions[sid] else {
            return SyncTransferResponse(status: 400, plaintext: TransferJSON.error("unknown session"))
        }
        sessions[sid] = nil

        let digest = sha256Hex(of: session.temporaryURL)
        guard digest == session.metadata.sha256, session.writtenBytes == session.metadata.size else {
            try? FileManager.default.removeItem(at: session.temporaryURL)
            return SyncTransferResponse(status: 410, plaintext: TransferJSON.error("checksum mismatch"))
        }

        do {
            let directory = try destinationDirectory()
            let fileName = destinationName(for: session.metadata)
            let destination = TransferNaming.uniqueDestination(directory: directory, fileName: fileName)
            try FileManager.default.moveItem(at: session.temporaryURL, to: destination)
            appendRecord(TransferRecord(
                id: session.metadata.id,
                direction: "received",
                kind: session.metadata.kind,
                name: fileName,
                size: session.metadata.size,
                at: Date(),
                path: destination.path,
                peer: device.deviceName,
                status: "done"
            ))
            postReceivedNotification(name: fileName, path: destination.path)
            // 文本片段顺带写入系统剪贴板（协议 §4）。
            if session.metadata.kind == "text",
               let content = try? String(contentsOf: destination, encoding: .utf8) {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(content, forType: .string)
            }
            return SyncTransferResponse(status: 200, plaintext: TransferJSON.finish(path: destination.path))
        } catch {
            return SyncTransferResponse(status: 500, plaintext: TransferJSON.error("finalize failed"))
        }
    }

    // MARK: - 发送（协议 §3，向 Android 端服务发起）

    @discardableResult
    func send(fileURL: URL, to target: SendTarget) async -> Bool {
        let fileId = UUID().uuidString.lowercased()
        let name = fileURL.lastPathComponent
        let attributes = try? FileManager.default.attributesOfItem(atPath: fileURL.path)
        let size = (attributes?[.size] as? NSNumber)?.doubleValue ?? 0
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else {
            markSendFailed(id: fileId, name: name, size: size, error: L10n.text("文件无法读取", "File is unreadable"))
            return false
        }
        defer { try? handle.close() }
        let metadata = TransferMetadata(
            id: fileId,
            kind: "file",
            name: name,
            size: size,
            mime: TransferMIME.guess(for: fileURL),
            sha256: handleStreamedSHA256(of: fileURL)
        )
        return await run(
            target: target,
            metadata: metadata,
            chunkReader: { offset, length in
                _ = try handle.seek(toOffset: UInt64(offset))
                return try handle.read(upToCount: length)
            }
        )
    }

    @discardableResult
    func send(text: String, to target: SendTarget) async -> Bool {
        let formatter = DateFormatter()
        formatter.dateFormat = "HHmmss"
        let stamp = formatter.string(from: Date())
        let data = Data(text.utf8)
        let digest = Data(SHA256.hash(data: data)).map { String(format: "%02x", $0) }.joined()
        let metadata = TransferMetadata(
            id: UUID().uuidString.lowercased(),
            kind: "text",
            name: "text-\(stamp)",
            size: Double(data.count),
            mime: "text/plain",
            sha256: digest
        )
        let payload = data
        return await run(
            target: target,
            metadata: metadata,
            chunkReader: { offset, length in
                let upper = min(offset + length, payload.count)
                guard offset < upper else { return nil }
                return payload.subdata(in: offset..<upper)
            }
        )
    }

    /// 发送流程：announce → chunk* → finish。
    /// 只有 announce 阶段会对网络层错误按 `[endpoint, fallbackEndpoint]` 依次回退；
    /// HTTP 非 2xx/401、响应校验失败与协议拒绝都不换端点；announce 接受后 chunk/finish 固定端点。
    private func run(
        target: SendTarget,
        metadata: TransferMetadata,
        chunkReader: (_ offset: Int, _ length: Int) throws -> Data?
    ) async -> Bool {
        let candidates = target.candidateEndpoints
        guard !candidates.isEmpty else {
            markSendFailed(id: metadata.id, name: metadata.name, size: metadata.size, error: L10n.text("设备端点未知，先在手机上打开一次 Luma", "Unknown device endpoint; open Luma on the phone first"))
            return false
        }
        var task = SendTask(
            id: metadata.id,
            name: metadata.name,
            size: metadata.size,
            confirmedBytes: 0,
            errorMessage: nil,
            isFinished: false
        )
        sendTasks.removeAll { $0.isFinished }
        sendTasks.append(task)
        func refresh() {
            if let index = sendTasks.firstIndex(where: { $0.id == task.id }) {
                sendTasks[index] = task
            }
        }

        do {
            // 1) announce：仅网络层错误才换候选端点（[主端点, 回退端点]）。
            var chosenEndpoint: TransferDeviceEndpoint?
            var chosenBase: String?
            var announceError: Error?
            for endpoint in candidates {
                let base = Self.baseURL(for: endpoint)
                do {
                    let announce: TransferAnnounceResponse = try await request(
                        base: base,
                        deviceId: target.deviceId,
                        path: "/v1/transfer/announce",
                        payload: JSONEncoder().encode(metadata)
                    )
                    guard announce.accepted else {
                        throw TransferError.rejected(announce.reason ?? "")
                    }
                    chosenEndpoint = endpoint
                    chosenBase = base
                    break
                } catch {
                    announceError = error
                    guard Self.isRetryableNetworkError(error) else { throw error }
                    // 网络错误：换下一个候选；全部失败时由循环后的 guard 抛最后一个错误。
                }
            }
            guard let chosenEndpoint, let base = chosenBase else {
                throw announceError ?? TransferError.rejected("no endpoint")
            }

            // 2) chunks：announce 接受后固定使用选中的端点，中途不再换地址。
            var offset = 0
            var seq = 0
            while offset < Int(metadata.size) {
                let length = min(TransferLimits.chunkBytes, Int(metadata.size) - offset)
                guard let chunk = try chunkReader(offset, length), !chunk.isEmpty else {
                    throw TransferError.rejected("read failed at \(offset)")
                }
                _ = try await request(
                    base: base,
                    deviceId: target.deviceId,
                    path: "/v1/transfer/chunk?sid=\(metadata.id)&seq=\(seq)",
                    payload: chunk
                ) as TransferStatusResponse
                offset += chunk.count
                seq += 1
                task.confirmedBytes = Double(offset)
                refresh()
            }

            // 3) finish
            let finish: TransferFinishResponse = try await request(
                base: base,
                deviceId: target.deviceId,
                path: "/v1/transfer/finish?sid=\(metadata.id)",
                payload: Data("{}".utf8)
            )
            guard finish.ok else {
                throw TransferError.rejected("finalize failed")
            }
            task.isFinished = true
            refresh()
            // 成功后刷新实际使用端点的 updatedAt：sync 端点保持 source=sync，discovery 保持 discovery。
            markEndpointSuccess(deviceId: target.deviceId, endpoint: chosenEndpoint)
            appendRecord(TransferRecord(
                id: metadata.id,
                direction: "sent",
                kind: metadata.kind,
                name: metadata.name,
                size: metadata.size,
                at: Date(),
                path: finish.path ?? "",
                peer: target.deviceName,
                status: "done"
            ))
            return true
        } catch {
            task.isFinished = true
            task.errorMessage = (error as? TransferError)?.userDescription ?? error.localizedDescription
            refresh()
            appendRecord(TransferRecord(
                id: metadata.id,
                direction: "sent",
                kind: metadata.kind,
                name: metadata.name,
                size: metadata.size,
                at: Date(),
                path: "",
                peer: target.deviceName,
                status: "failed"
            ))
            return false
        }
    }

    /// 拼 Android 端传输服务的 base URL（IPv6 字面量需要方括号）。
    private static func baseURL(for endpoint: TransferDeviceEndpoint) -> String {
        let host = endpoint.ip.contains(":") && !endpoint.ip.hasPrefix("[")
            ? "[\(endpoint.ip)]"
            : endpoint.ip
        return "http://\(host):\(endpoint.port)"
    }

    /// 仅网络层错误（连不上/超时/连接中断/DNS 失败等）才值得在 announce 阶段换候选端点；
    /// HTTP 非 2xx/401、响应校验失败、协议拒绝都不换端点。
    static func isRetryableNetworkError(_ error: Error) -> Bool {
        let code: URLError.Code
        if let urlError = error as? URLError {
            code = urlError.code
        } else {
            let nsError = error as NSError
            guard nsError.domain == NSURLErrorDomain else { return false }
            code = URLError.Code(rawValue: nsError.code)
        }
        switch code {
        case .cancelled, .userCancelledAuthentication, .userAuthenticationRequired:
            return false
        default:
            return true
        }
    }

    // MARK: - 请求封装（加密信封由 SyncCrypto 处理，AAD = 路径含查询串）

    private struct TransferAnnounceResponse: Codable {
        let accepted: Bool
        let reason: String?
    }

    private struct TransferStatusResponse: Codable {
        let ok: Bool
    }

    private struct TransferFinishResponse: Codable {
        let ok: Bool
        let path: String?
    }

    private func request<Response: Codable>(
        base: String,
        deviceId: String,
        path: String,
        payload: Data,
        as expect: Response.Type = Response.self
    ) async throws -> Response {
        guard let device = registry.device(matchingDeviceId: deviceId) else {
            throw TransferError.rejected("not paired")
        }
        let key = SyncCrypto.deriveAeadKey(
            pairingKey: device.key,
            macDeviceId: macDeviceId,
            androidDeviceId: device.deviceId
        )
        let sealed = try SyncCrypto.seal(payload, key: key, path: path)
        let body = try JSONEncoder().encode(SyncCryptoBody(
            nonce: sealed.nonce.base64EncodedString(),
            ciphertext: sealed.ciphertext.base64EncodedString()
        ))
        var request = URLRequest(url: URL(string: base + path)!)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("Luma \(device.token)", forHTTPHeaderField: "Authorization")
        request.httpBody = body
        request.timeoutInterval = 30

        let (data, http) = try await transport(request)
        guard (200..<300).contains(http.statusCode) else {
            throw TransferError.rejected("HTTP \(http.statusCode)")
        }
        let wire = try JSONDecoder().decode(SyncCryptoBody.self, from: data)
        guard let nonce = Data(base64Encoded: wire.nonce),
              let ciphertext = Data(base64Encoded: wire.ciphertext),
              let plaintext = SyncCrypto.open(nonce: nonce, ciphertext: ciphertext, key: key, path: path) else {
            throw TransferError.rejected("malformed response")
        }
        return try JSONDecoder().decode(Response.self, from: plaintext)
    }

    // MARK: - 记录与收尾

    private func appendRecord(_ record: TransferRecord) {
        records.insert(record, at: 0)
        if records.count > 200 { records.removeLast(records.count - 200) }
        if let data = try? JSONEncoder().encode(records) {
            defaults.set(data, forKey: Self.recordsStorageKey)
        }
    }

    private func persistEndpoints() {
        if let data = try? JSONEncoder().encode(syncEndpoints) {
            defaults.set(data, forKey: Self.syncEndpointsStorageKey)
        }
        if let data = try? JSONEncoder().encode(discoveredEndpoints) {
            defaults.set(data, forKey: Self.discoveryEndpointsStorageKey)
        }
        // 降级兼容：旧 key 始终写「当前最佳端点」（发现端点优先于同步缓存），旧版本仍能读到最近地址。
        var best = syncEndpoints
        for (deviceId, endpoint) in discoveredEndpoints {
            best[deviceId] = endpoint
        }
        if let data = try? JSONEncoder().encode(best) {
            defaults.set(data, forKey: Self.endpointsStorageKey)
        }
    }

    /// 读取端点：优先新的分来源 key；两个新 key 都不存在（首次升级）时迁移旧版单一 key。
    /// 旧 `luma.transfer.endpoints.v1` 条目没有 source 字段 → 迁入 sync（同步缓存）；
    /// 若条目显式带 source=discovery（过渡版本写的）→ 迁入 discovery。旧 JSON 解码失败时
    /// 静默按空处理，不崩溃。
    private func loadEndpoints() {
        let syncData = defaults.data(forKey: Self.syncEndpointsStorageKey)
        let discoveryData = defaults.data(forKey: Self.discoveryEndpointsStorageKey)
        if syncData != nil || discoveryData != nil {
            if let syncData,
               let stored = try? JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: syncData) {
                for (deviceId, endpoint) in stored {
                    syncEndpoints[deviceId] = Self.normalized(endpoint, source: TransferEndpointSource.sync)
                }
            }
            if let discoveryData,
               let stored = try? JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: discoveryData) {
                for (deviceId, endpoint) in stored {
                    discoveredEndpoints[deviceId] = Self.normalized(endpoint, source: TransferEndpointSource.discovery)
                }
            }
            return
        }
        guard let legacyData = defaults.data(forKey: Self.endpointsStorageKey),
              let legacy = try? JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyData),
              !legacy.isEmpty else { return }
        for (deviceId, endpoint) in legacy {
            if endpoint.source == TransferEndpointSource.discovery {
                discoveredEndpoints[deviceId] = Self.normalized(endpoint, source: TransferEndpointSource.discovery)
            } else {
                syncEndpoints[deviceId] = Self.normalized(endpoint, source: TransferEndpointSource.sync)
            }
        }
        // 迁移完成后落盘新 key，并把旧 key 重写为「当前最佳端点」。
        persistEndpoints()
    }

    private static func normalized(_ endpoint: TransferDeviceEndpoint, source: String) -> TransferDeviceEndpoint {
        var copy = endpoint
        copy.source = source
        return copy
    }

    private func markSendFailed(id: String, name: String, size: Double, error: String) {
        sendTasks.removeAll { $0.id == id && $0.isFinished }
        sendTasks.append(SendTask(
            id: id,
            name: name,
            size: size,
            confirmedBytes: 0,
            errorMessage: error,
            isFinished: true
        ))
    }

    private func abandonSession(_ sid: String) {
        if let session = sessions[sid] {
            try? FileManager.default.removeItem(at: session.temporaryURL)
        }
        sessions[sid] = nil
    }

    private func destinationDirectory() throws -> URL {
        try destinationProvider()
    }

    private func destinationName(for metadata: TransferMetadata) -> String {
        if metadata.kind == "text" {
            // 协议 §4：Mac 端文本片段固定落成「剪贴板片段-<time>.txt」，不沿用发送端标题。
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX")
            formatter.dateFormat = "HHmmss"
            return "剪贴板片段-\(formatter.string(from: Date())).txt"
        }
        return TransferNaming.sanitized(metadata.name)
    }

    private func sha256Hex(of url: URL) -> String {
        guard let stream = InputStream(url: url) else { return "" }
        stream.open()
        defer { stream.close() }
        let hasher = StreamingSHA256()
        let capacity = TransferLimits.chunkBytes
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: capacity, alignment: 1)
        defer { buffer.deallocate() }
        while stream.hasBytesAvailable {
            let read = stream.read(buffer, maxLength: capacity)
            guard read > 0 else { break }
            hasher.update(Data(bytes: buffer, count: read))
        }
        return hasher.finalHex()
    }

    private func handleStreamedSHA256(of url: URL) -> String {
        let value = sha256Hex(of: url)
        return value.isEmpty ? "unknown" : value
    }

    /// 启动清理：残留 24 小时以上的 .tmp-* 会话文件（协议 §5）。
    private func cleanStaleTemporaryFiles() {
        guard let directory = try? destinationDirectory() else { return }
        let cutoff = Date().addingTimeInterval(-24 * 3600)
        guard let items = try? FileManager.default.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: [.contentModificationDateKey]
        ) else { return }
        for item in items where item.lastPathComponent.hasPrefix(".tmp-") {
            let modified = (try? item.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            if modified < cutoff {
                try? FileManager.default.removeItem(at: item)
            }
        }
    }

    private func respond(accepted: Bool, reason: String?) -> SyncTransferResponse {
        let plaintext = TransferJSON.announce(accepted: accepted, reason: reason)
        return SyncTransferResponse(status: 200, plaintext: plaintext)
    }

    private func postReceivedNotification(name: String, path: String) {
        notifier(name, path)
    }

    private static func postSystemNotification(name: String, path: String) {
        let content = UNMutableNotificationContent()
        content.title = L10n.text("收到文件", "File Received")
        content.body = name
        content.subtitle = L10n.text("Luma 文件传输", "Luma Transfer")
        // 点击通知时由 AppDelegate 读取该路径并在 Finder 中显示。
        content.userInfo = ["path": path]
        let request = UNNotificationRequest(
            identifier: "luma-transfer-\(UUID().uuidString)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request)
    }
}

// MARK: - 响应构造（标准 JSON 编码，协议 §3 的字段名）

enum TransferJSON {
    static var status: Data {
        (try? JSONEncoder().encode(["ok": true])) ?? Data("{}".utf8)
    }

    static func error(_ message: String) -> Data {
        struct Body: Codable { let error: String }
        return (try? JSONEncoder().encode(Body(error: message))) ?? Data("{}".utf8)
    }

    static func announce(accepted: Bool, reason: String?) -> Data {
        struct Body: Codable { let accepted: Bool; let reason: String? }
        return (try? JSONEncoder().encode(Body(accepted: accepted, reason: reason))) ?? Data("{}".utf8)
    }

    static func finish(path: String) -> Data {
        struct Body: Codable { let ok: Bool; let path: String }
        return (try? JSONEncoder().encode(Body(ok: true, path: path))) ?? Data("{}".utf8)
    }
}

enum TransferMIME {
    static func guess(for url: URL) -> String {
        let ext = url.pathExtension.lowercased()
        let table = [
            "txt": "text/plain", "md": "text/markdown", "png": "image/png", "jpg": "image/jpeg",
            "jpeg": "image/jpeg", "gif": "image/gif", "heic": "image/heic", "webp": "image/webp",
            "pdf": "application/pdf", "zip": "application/zip", "mp4": "video/mp4",
            "mov": "video/quicktime", "mp3": "audio/mpeg", "m4a": "audio/mp4",
            "json": "application/json", "csv": "text/csv",
        ]
        return table[ext] ?? "application/octet-stream"
    }
}

enum TransferError: LocalizedError {
    case rejected(String)

    var userDescription: String {
        switch self {
        case .rejected(let reason):
            return L10n.text("对方拒绝或传输失败：\(reason)", "Rejected or failed: \(reason)")
        }
    }

    var errorDescription: String? { userDescription }
}
