import Foundation
import Network

// MARK: - HTTP 请求（解析出的最小形态）

/// 手写 HTTP/1.1 子集：请求行 + 头 + Content-Length 定长的 body，
/// 每个请求处理完即关连接（`Connection: close`），不支持 keep-alive 与分块编码。
struct SyncHTTPRequest {
    let method: String
    /// 原始请求目标（路径含查询串）。作为 AEAD 的 AAD 使用（传输协议 §2）。
    let target: String
    let path: String
    let query: [String: String]
    let headers: [String: String]
    let body: Data
    /// 连接对端 IPv4（用于记录 Android 端的传输端点，协议 §1）。
    let remoteAddress: String?

    var authorizationToken: String? {
        guard let value = headers["authorization"],
              value.lowercased().hasPrefix("luma ") else { return nil }
        return String(value.dropFirst(5)).trimmingCharacters(in: .whitespaces)
    }
}

/// `/v1/transfer/*` 的处理协议（由 `TransferManager` 实现）。
/// 传入的是解密后的明文，返回的明文由 `SyncServer` 负责加密回包。
@MainActor
protocol SyncTransferHandling: AnyObject {
    func handle(request: SyncTransferRequest, device: SyncPairedDevice) async -> SyncTransferResponse
    /// Android 同步信封携带 transferPort 时更新该设备的传输端点。
    func noteDeviceEndpoint(deviceId: String, ip: String, port: Int)
}

struct SyncTransferRequest {
    /// 路径（不含查询串）。
    let path: String
    let query: [String: String]
    let plaintext: Data
}

struct SyncTransferResponse {
    let status: Int
    let plaintext: Data
}

/// 加密封包的 wire 形态（协议 §3），请求与响应共用。
struct SyncCryptoBody: Codable {
    let nonce: String
    let ciphertext: String
}

enum SyncHTTPError: Error {
    case malformed
    case tooLarge
    case notFound
    case methodNotAllowed
    case unauthorized
    case forbidden
    case payloadTooLarge
    case internalError
}

// MARK: - 监听启动策略（纯状态，便于单测）

/// `SyncServer` 的监听启动策略：
/// - 首次尝试固定端口；失败（端口被占用/绑定失败）后回退一次系统临时端口；
/// - 每次尝试与每次 `stop()` 都推进代际；旧代际（旧 listener）的迟到回调一律忽略；
/// - `stop()` 之后旧 listener 的 failed/cancelled 不会再触发回退或状态回调。
struct SyncListenerLifecycle: Equatable {
    enum Port: Equatable {
        case fixed(UInt16)
        case ephemeral
    }

    enum Transition: Equatable {
        /// 回调属于旧代际或已停止：忽略。
        case ignore
        /// 当前 listener ready。
        case ready
        /// 当前 listener 失败，应使用新代际回退到临时端口。
        case fallback(generation: UInt64, port: Port)
        /// 固定端口与临时端口都失败：上报离线。
        case failed
        /// 当前 listener 被取消：上报离线。
        case cancelled
    }

    private(set) var generation: UInt64 = 0
    private(set) var isUsingFallback = false

    /// 开始一轮启动：返回本次尝试的代际与端口（固定端口）。
    mutating func start(fixedPort: UInt16) -> (generation: UInt64, port: Port) {
        generation &+= 1
        isUsingFallback = false
        return (generation, .fixed(fixedPort))
    }

    /// 停止：推进代际，使所有在途回调失效；之后不再回退。
    mutating func stop() {
        generation &+= 1
        isUsingFallback = false
    }

    mutating func handleReady(generation attempt: UInt64) -> Transition {
        guard attempt == generation else { return .ignore }
        return .ready
    }

    mutating func handleFailure(generation attempt: UInt64) -> Transition {
        guard attempt == generation else { return .ignore }
        if !isUsingFallback {
            isUsingFallback = true
            generation &+= 1
            return .fallback(generation: generation, port: .ephemeral)
        }
        isUsingFallback = false
        return .failed
    }

    mutating func handleCancelled(generation attempt: UInt64) -> Transition {
        guard attempt == generation else { return .ignore }
        generation &+= 1
        isUsingFallback = false
        return .cancelled
    }
}

// MARK: - 同步服务器

/// 局域网同步服务端（协议 §1–§3）。`NWListener` 上手写 HTTP/1.1 子集，
/// 零第三方依赖；仅接受 `/v1/pair`、`/v1/sync` 与 `/v1/transfer/*` 路由。
/// 传输层监听所有网卡，但在 accept 阶段拒绝非局域网/回环地址（协议 §1）。
///
/// 监听端口优先固定为 `preferredPort`，被占用时回退系统临时端口；Bonjour 广播
/// `_luma._tcp`（`Luma-<deviceId 前 8 位>`，TXT 见 `SyncBonjour`），端口由 SRV 携带。
/// 生命周期方法（`start`/`stop`）与状态回调都在主线程串行执行。
final class SyncServer {
    static let enabledStorageKey = "luma.sync.enabled.v1"
    static let maximumHeaderBytes = 64 * 1024
    static let maximumBodyBytes = 8 * 1024 * 1024
    /// 首选固定端口：Android 端与配对二维码/旧缓存可预期同一端口；被占用时回退临时端口。
    static let preferredPort: UInt16 = 47821

    private let engine: SyncEngine
    private let registry: SyncDeviceRegistry
    private let transferHandler: (any SyncTransferHandling)?
    private let queue = DispatchQueue(label: "app.luma.sync.server")
    /// 以下生命周期状态只在主线程读写（start/stop 与派发回主线程的 listener 回调）。
    private var listener: NWListener?
    private var lifecycle = SyncListenerLifecycle()
    private var buffers: [ObjectIdentifier: Data] = [:]
    private var remoteAddresses: [ObjectIdentifier: String] = [:]
    private let sessionLock = NSLock()
    private var session: SyncPairingSession?

    var onStateChanged: ((Bool) -> Void)?

    init(
        engine: SyncEngine,
        registry: SyncDeviceRegistry = SyncDeviceRegistry(),
        transferHandler: (any SyncTransferHandling)? = nil
    ) {
        self.engine = engine
        self.registry = registry
        self.transferHandler = transferHandler
    }

    var isRunning: Bool { listener?.state == .ready }

    var port: UInt16? {
        guard let listener else { return nil }
        return listener.port?.rawValue
    }

    // MARK: - 生命周期

    func start() {
        guard listener == nil else { return }
        let attempt = lifecycle.start(fixedPort: Self.preferredPort)
        launchListener(port: Self.endpointPort(for: attempt.port), generation: attempt.generation)
    }

    func stop() {
        // 先推进代际再取消：旧 listener 的 cancelled/failed 回调会因代际与身份不匹配被丢弃，
        // 既不会清掉之后的 listener，也不会在 stop 后触发回退。
        lifecycle.stop()
        let old = listener
        listener = nil
        old?.cancel()
        queue.async { [weak self] in
            self?.buffers.removeAll()
            self?.remoteAddresses.removeAll()
        }
        setSession(nil)
        onStateChanged?(false)
    }

    private static func endpointPort(for port: SyncListenerLifecycle.Port) -> NWEndpoint.Port {
        switch port {
        case .fixed(let value): return NWEndpoint.Port(rawValue: value) ?? .any
        case .ephemeral: return .any
        }
    }

    private func launchListener(port: NWEndpoint.Port, generation: UInt64) {
        let isFallback = lifecycle.isUsingFallback
        do {
            let listener = try NWListener(using: .tcp, on: port)
            listener.service = NWListener.Service(
                name: SyncBonjour.serviceName(deviceId: engine.deviceId),
                type: SyncBonjour.serviceType,
                txtRecord: SyncBonjour.txtRecord(deviceId: engine.deviceId, role: .mac)
            )
            listener.newConnectionHandler = { [weak self] connection in
                self?.accept(connection)
            }
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                guard let self, let listener else { return }
                self.handleListenerState(state, listener: listener, generation: generation)
            }
            self.listener = listener
            listener.start(queue: queue)
            SyncLog.info("sync listener starting (port=\(isFallback ? "ephemeral" : String(port.rawValue)), fallback=\(isFallback))")
        } catch {
            SyncLog.error("sync listener init failed (port=\(isFallback ? "ephemeral" : String(port.rawValue))): \(error)")
            handleListenerFailure(generation: generation)
        }
    }

    /// listener 回调在内部队列上；统一切回主线程处理，与 start/stop 串行。
    private func handleListenerState(_ state: NWListener.State, listener: NWListener, generation: UInt64) {
        DispatchQueue.main.async { [weak self, weak listener] in
            guard let self, let listener else { return }
            // 身份 + 代际双重校验：旧 listener 的迟到回调（stop 后、回退后）直接丢弃。
            guard generation == self.lifecycle.generation, self.listener === listener else { return }
            switch state {
            case .ready:
                _ = self.lifecycle.handleReady(generation: generation)
                SyncLog.info("sync listener ready on port \(listener.port?.rawValue ?? 0) service=\(SyncBonjour.serviceName(deviceId: self.engine.deviceId))")
                self.renewPairingSession()
                self.onStateChanged?(true)
            case .failed(let error):
                SyncLog.error("sync listener failed: \(error)")
                self.listener = nil
                listener.cancel()
                self.handleListenerFailure(generation: generation)
            case .cancelled:
                _ = self.lifecycle.handleCancelled(generation: generation)
                SyncLog.info("sync listener cancelled")
                self.listener = nil
                self.onStateChanged?(false)
            case .waiting(let error):
                SyncLog.info("sync listener waiting: \(error)")
            default:
                break
            }
        }
    }

    /// 启动/绑定失败：固定端口失败回退一次临时端口；临时端口再失败才上报离线。
    private func handleListenerFailure(generation: UInt64) {
        switch lifecycle.handleFailure(generation: generation) {
        case .fallback(let nextGeneration, let port):
            SyncLog.info("sync listener falling back to ephemeral port (generation=\(nextGeneration))")
            launchListener(port: Self.endpointPort(for: port), generation: nextGeneration)
        case .failed:
            listener = nil
            SyncLog.error("sync listener failed on fixed and ephemeral ports")
            onStateChanged?(false)
        case .ignore, .ready, .cancelled:
            break
        }
    }

    // MARK: - 配对会话

    /// 生成新的配对会话（旧二维码随之失效）。
    @discardableResult
    func renewPairingSession() -> SyncPairingSession {
        let session = SyncPairingSession()
        setSession(session)
        return session
    }

    var pairingSession: SyncPairingSession? {
        sessionLock.lock()
        defer { sessionLock.unlock() }
        return session
    }

    private func setSession(_ newValue: SyncPairingSession?) {
        sessionLock.lock()
        session = newValue
        sessionLock.unlock()
    }

    // MARK: - 连接处理

    private func accept(_ connection: NWConnection) {
        buffers[ObjectIdentifier(connection)] = Data()
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                // 只服务局域网/回环对端；监听器本身仍是双栈的（协议 §1）。
                guard let ip = Self.remoteAddress(of: connection),
                      SyncLocalAddress.isLocalNetwork(ip) else {
                    connection.cancel()
                    return
                }
                self.remoteAddresses[ObjectIdentifier(connection)] = ip
                self.receive(connection)
            case .failed, .cancelled:
                self.buffers[ObjectIdentifier(connection)] = nil
                self.remoteAddresses[ObjectIdentifier(connection)] = nil
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    /// 对端地址文本。监听器是双栈的，IPv4 客户端常以 v4-mapped IPv6（::ffff:a.b.c.d）
    /// 出现；这里统一还原成点分 IPv4，供传输端点直接拼 URL。
    static func remoteAddress(of connection: NWConnection) -> String? {
        guard case .hostPort(let host, _)? = connection.currentPath?.remoteEndpoint else { return nil }
        switch host {
        case .ipv4(let address):
            let bytes = [UInt8](address.rawValue)
            guard bytes.count == 4 else { return nil }
            return bytes.map(String.init).joined(separator: ".")
        case .ipv6(let address):
            let bytes = [UInt8](address.rawValue)
            guard bytes.count == 16 else { return nil }
            let isMappedIPv4 = bytes[0..<10].allSatisfy { $0 == 0 } && bytes[10] == 0xff && bytes[11] == 0xff
            if isMappedIPv4 {
                return "\(bytes[12]).\(bytes[13]).\(bytes[14]).\(bytes[15])"
            }
            var text = [CChar](repeating: 0, count: Int(INET6_ADDRSTRLEN))
            let formatted = Data(bytes).withUnsafeBytes { raw -> String? in
                guard let base = raw.baseAddress,
                      inet_ntop(AF_INET6, base, &text, socklen_t(INET6_ADDRSTRLEN)) != nil else {
                    return nil
                }
                return String(cString: text)
            }
            return formatted
        default:
            return nil
        }
    }

    private func receive(_ connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            defer {
                // 只要有数据还没处理完就继续收；错误或连接结束则清理。
                if error == nil && !isComplete {
                    self.receive(connection)
                }
            }
            let id = ObjectIdentifier(connection)
            guard var buffer = self.buffers[id] else { return }
            if let data { buffer.append(data) }

            guard buffer.count <= Self.maximumHeaderBytes + Self.maximumBodyBytes else {
                self.buffers[id] = nil
                self.respond(connection, status: 413, body: Data("{}".utf8))
                return
            }
            self.buffers[id] = buffer

            guard var request = Self.parseRequest(from: buffer) else {
                // 数据没到齐：继续接收；这条 defer 已安排下一次 receive。
                return
            }
            request = SyncHTTPRequest(
                method: request.method,
                target: request.target,
                path: request.path,
                query: request.query,
                headers: request.headers,
                body: request.body,
                remoteAddress: self.remoteAddresses[id]
            )
            self.buffers[id] = nil
            self.remoteAddresses[id] = nil

            self.route(request) { result in
                switch result {
                case .success(let response):
                    self.respond(connection, status: response.status, body: response.body)
                case .failure(let error):
                    let status: Int
                    switch error {
                    case .notFound, .malformed, .tooLarge: status = 400
                    case .methodNotAllowed: status = 405
                    case .unauthorized: status = 401
                    case .forbidden: status = 403
                    case .payloadTooLarge: status = 413
                    case .internalError: status = 500
                    }
                    self.respond(connection, status: status, body: Data("{}".utf8))
                }
            }
        }
    }

    /// 头齐了再看 Content-Length 够不够 body；不够返回 nil 表示继续等。
    static func parseRequest(from data: Data) -> SyncHTTPRequest? {
        guard let headerEnd = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let headerData = data.subdata(in: data.startIndex..<headerEnd.lowerBound)
        guard let headerText = String(data: headerData, encoding: .utf8) else { return nil }
        var lines = headerText.components(separatedBy: "\r\n")
        guard !lines.isEmpty else { return nil }
        let requestLine = lines.removeFirst()
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 2 else { return nil }
        let method = String(parts[0]).uppercased()
        let target = String(parts[1])
        let path = target.split(separator: "?").first.map(String.init) ?? target

        var headers: [String: String] = [:]
        for line in lines {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let name = String(line[line.startIndex..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
            let value = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
            headers[name] = value
        }

        // 查询串解析（传输协议的 sid/seq 在这里）。
        var query: [String: String] = [:]
        if let questionMark = target.firstIndex(of: "?") {
            let queryString = String(target[target.index(after: questionMark)...])
            for pair in queryString.split(separator: "&") {
                let pieces = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
                guard let rawKey = pieces.first else { continue }
                let key = rawKey.removingPercentEncoding ?? String(rawKey)
                let rawValue = pieces.count > 1 ? String(pieces[1]) : ""
                let value = rawValue.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? rawValue
                if query[key] == nil { query[key] = value }
            }
        }

        let contentLength = Int(headers["content-length"] ?? "0") ?? 0
        guard contentLength <= maximumBodyBytes else { return nil }
        let bodyStart = headerEnd.upperBound
        let bodyLength = data.count - data.distance(from: data.startIndex, to: bodyStart)
        guard bodyLength >= contentLength else { return nil }
        let body = data.subdata(in: bodyStart..<data.index(bodyStart, offsetBy: contentLength))
        return SyncHTTPRequest(
            method: method,
            target: target,
            path: path,
            query: query,
            headers: headers,
            body: body,
            remoteAddress: nil
        )
    }

    // MARK: - 路由

    private struct Response {
        let status: Int
        let body: Data
    }

    private func route(_ request: SyncHTTPRequest, completion: @escaping (Result<Response, SyncHTTPError>) -> Void) {
        if request.path.hasPrefix("/v1/transfer/") {
            guard let transferHandler else {
                completion(.failure(.notFound))
                return
            }
            handleTransfer(request, handler: transferHandler, completion: completion)
            return
        }
        switch (request.method, request.path) {
        case ("POST", "/v1/pair"):
            handlePairing(request, completion: completion)

        case ("POST", "/v1/sync"):
            handleSync(request, completion: completion)

        case (_, "/v1/pair"), (_, "/v1/sync"):
            completion(.failure(.methodNotAllowed))

        default:
            completion(.failure(.notFound))
        }
    }

    // MARK: - /v1/pair（协议 §2）

    private struct PairRequestBody: Codable {
        let deviceId: String
        let deviceName: String
        let platform: String
        let proof: String
    }

    private struct PairResponseBody: Codable {
        let token: String
        let deviceName: String
        let protocolVersion: Int

        enum CodingKeys: String, CodingKey {
            case token, deviceName
            case protocolVersion = "protocol"
        }
    }

    private func handlePairing(_ request: SyncHTTPRequest, completion: @escaping (Result<Response, SyncHTTPError>) -> Void) {
        guard let body = try? JSONDecoder().decode(PairRequestBody.self, from: request.body) else {
            completion(.failure(.malformed))
            return
        }
        guard body.deviceId.count <= 128,
              body.deviceName.count <= 128,
              body.platform.count <= 32 else {
            completion(.failure(.malformed))
            return
        }
        guard let session = pairingSession,
              session.verify(deviceId: body.deviceId, deviceName: body.deviceName, platform: body.platform, proof: body.proof) else {
            completion(.failure(.forbidden))
            return
        }

        var token = [UInt8](repeating: 0, count: 24)
        _ = SecRandomCopyBytes(kSecRandomDefault, token.count, &token)
        let device = SyncPairedDevice(
            deviceId: body.deviceId,
            deviceName: body.deviceName,
            platform: body.platform,
            token: Data(token).base64URLEncodedString,
            key: session.pairingKey,
            grantedAt: Date()
        )
        registry.register(device)

        let response = PairResponseBody(
            token: device.token,
            deviceName: Host.current().localizedName ?? "Mac",
            protocolVersion: 1
        )
        let data = (try? JSONEncoder().encode(response)) ?? Data("{}".utf8)
        completion(.success(Response(status: 200, body: data)))
    }

    // MARK: - /v1/sync（协议 §3–§6）

    private func handleSync(_ request: SyncHTTPRequest, completion: @escaping (Result<Response, SyncHTTPError>) -> Void) {
        guard let token = request.authorizationToken,
              let device = registry.device(matchingToken: token) else {
            completion(.failure(.unauthorized))
            return
        }
        guard let wire = try? JSONDecoder().decode(SyncCryptoBody.self, from: request.body),
              let nonce = Data(base64Encoded: wire.nonce),
              let ciphertext = Data(base64Encoded: wire.ciphertext),
              nonce.count == 12 else {
            completion(.failure(.malformed))
            return
        }

        let key = SyncCrypto.deriveAeadKey(
            pairingKey: device.key,
            macDeviceId: engine.deviceId,
            androidDeviceId: device.deviceId
        )
        // AAD = 请求目标（含查询串）。/v1/sync 不带查询，与同步协议 §3 的字节串等价。
        guard let plaintext = SyncCrypto.open(nonce: nonce, ciphertext: ciphertext, key: key, path: request.target),
              let remote = try? JSONDecoder().decode(SyncEnvelope.self, from: plaintext) else {
            completion(.failure(.malformed))
            return
        }
        guard remote.protocolVersion <= 1 else {
            // 未来协议版本：明确拒绝而不是盲同步（协议 §8）。
            completion(.failure(.notFound))
            return
        }

        // Android 信封携带传输端口时，缓存「该手机此刻的 ip:port」（传输协议 §1）。
        if let transferHandler, let port = remote.transferPort, let ip = request.remoteAddress {
            let deviceId = device.deviceId
            Task { @MainActor in
                transferHandler.noteDeviceEndpoint(deviceId: deviceId, ip: ip, port: port)
            }
        }

        Task { @MainActor in
            let merged = engine.handleSync(remote: remote)
            guard let mergedData = try? JSONEncoder().encode(merged),
                  let sealed = try? SyncCrypto.seal(mergedData, key: key, path: request.target) else {
                completion(.failure(.internalError))
                return
            }
            let body = try? JSONEncoder().encode(SyncCryptoBody(
                nonce: sealed.nonce.base64EncodedString(),
                ciphertext: sealed.ciphertext.base64EncodedString()
            ))
            guard let body else {
                completion(.failure(.internalError))
                return
            }
            completion(.success(Response(status: 200, body: body)))
        }
    }

    // MARK: - /v1/transfer/*（docs/transfer-protocol.md）

    /// 传输路由：解密 → 交给 TransferManager（主线程）→ 加密回包。
    /// AAD 严格用请求目标（含 sid/seq 查询串，协议 §2）。
    private func handleTransfer(
        _ request: SyncHTTPRequest,
        handler: any SyncTransferHandling,
        completion: @escaping (Result<Response, SyncHTTPError>) -> Void
    ) {
        guard request.method == "POST" else {
            completion(.failure(.methodNotAllowed))
            return
        }
        guard let token = request.authorizationToken,
              let device = registry.device(matchingToken: token) else {
            completion(.failure(.unauthorized))
            return
        }
        guard let wire = try? JSONDecoder().decode(SyncCryptoBody.self, from: request.body),
              let nonce = Data(base64Encoded: wire.nonce),
              let ciphertext = Data(base64Encoded: wire.ciphertext),
              nonce.count == 12 else {
            completion(.failure(.malformed))
            return
        }
        let key = SyncCrypto.deriveAeadKey(
            pairingKey: device.key,
            macDeviceId: engine.deviceId,
            androidDeviceId: device.deviceId
        )
        guard let plaintext = SyncCrypto.open(nonce: nonce, ciphertext: ciphertext, key: key, path: request.target) else {
            completion(.failure(.malformed))
            return
        }

        let transferRequest = SyncTransferRequest(
            path: request.path,
            query: request.query,
            plaintext: plaintext
        )
        let target = request.target
        let pairedDevice = device
        Task { @MainActor in
            let response = await handler.handle(request: transferRequest, device: pairedDevice)
            guard let sealed = try? SyncCrypto.seal(response.plaintext, key: key, path: target) else {
                completion(.failure(.internalError))
                return
            }
            let body = try? JSONEncoder().encode(SyncCryptoBody(
                nonce: sealed.nonce.base64EncodedString(),
                ciphertext: sealed.ciphertext.base64EncodedString()
            ))
            guard let body else {
                completion(.failure(.internalError))
                return
            }
            completion(.success(Response(status: response.status, body: body)))
        }
    }

    // MARK: - 响应

    private func respond(_ connection: NWConnection, status: Int, body: Data) {
        let reason: String
        switch status {
        case 200: reason = "OK"
        case 400: reason = "Bad Request"
        case 401: reason = "Unauthorized"
        case 403: reason = "Forbidden"
        case 405: reason = "Method Not Allowed"
        case 413: reason = "Payload Too Large"
        case 500: reason = "Internal Server Error"
        default: reason = "Error"
        }
        var head = "HTTP/1.1 \(status) \(reason)\r\n"
        head += "Content-Type: application/json\r\n"
        head += "Content-Length: \(body.count)\r\n"
        head += "Connection: close\r\n\r\n"
        var payload = Data(head.utf8)
        payload.append(body)
        connection.send(content: payload, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }
}
