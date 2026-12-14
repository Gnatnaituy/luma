import CommonCrypto
import CryptoKit
import Foundation

// MARK: - base64url

extension Data {
    /// URL 安全、无填充的 base64（配对二维码与 token 的编码形式，协议 §2）。
    var base64URLEncodedString: String {
        base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func base64URLDecoded(_ text: String) -> Data? {
        var value = text
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        while value.count % 4 != 0 { value += "=" }
        return Data(base64Encoded: value)
    }
}

// MARK: - AEAD（协议 §3）

enum SyncCrypto {
    /// 会话密钥：HKDF-SHA256(ikm=配对key, salt="luma-sync-v1"+macId+androidId, info="luma-aead-v1", 32B)。
    static func deriveAeadKey(pairingKey: Data, macDeviceId: String, androidDeviceId: String) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: pairingKey),
            salt: Data("luma-sync-v1".utf8) + Data(macDeviceId.utf8) + Data(androidDeviceId.utf8),
            info: Data("luma-aead-v1".utf8),
            outputByteCount: 32
        )
    }

    /// 配对证明：HMAC-SHA256(key, deviceId\ndevName\nplatform)（协议 §2）。
    static func pairingProof(key: Data, deviceId: String, deviceName: String, platform: String) -> Data {
        let payload = Data("\(deviceId)\n\(deviceName)\n\(platform)".utf8)
        let mac = HMAC<SHA256>.authenticationCode(for: payload, using: SymmetricKey(data: key))
        return Data(mac)
    }

    /// 加密封包：随机 12 字节 nonce，密文 = AES-256-GCM ct||tag，
    /// AAD 绑定请求路径。wire 形式见协议 §3 的 `{nonce, ciphertext}`。
    static func seal(_ plaintext: Data, key: SymmetricKey, path: String) throws -> (nonce: Data, ciphertext: Data) {
        let nonce = AES.GCM.Nonce()
        let sealed = try AES.GCM.seal(
            plaintext,
            using: key,
            nonce: nonce,
            authenticating: Data(path.utf8)
        )
        // `sealed.ciphertext` 不含 tag，必须显式拼接，
        // 与 Android javax Cipher.doFinal 的 ct||tag 输出形态一致（协议 §3）。
        return (Data(nonce), sealed.ciphertext + sealed.tag)
    }

    static func open(nonce: Data, ciphertext: Data, key: SymmetricKey, path: String) -> Data? {
        // wire 形态为 ct||tag：拆成 ciphertext 与 tag 两段再构造 SealedBox。
        guard ciphertext.count > 16 else { return nil }
        let tag = Data(ciphertext.suffix(16))
        let body = Data(ciphertext.dropLast(16))
        guard let box = try? AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: nonce),
            ciphertext: body,
            tag: tag
        ) else {
            return nil
        }
        return try? AES.GCM.open(box, using: key, authenticating: Data(path.utf8))
    }
}

// MARK: - 已配对设备（钥匙串）

/// 一台已配对的移动设备。密钥与 token 只存本机钥匙串（协议 §2）。
struct SyncPairedDevice: Codable, Equatable, Identifiable {
    let deviceId: String
    let deviceName: String
    let platform: String
    let token: String
    let key: Data
    let grantedAt: Date

    var id: String { deviceId }

    enum CodingKeys: String, CodingKey {
        case deviceId, deviceName, platform, token, key
        case grantedAt
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try container.decode(String.self, forKey: .deviceId)
        deviceName = try container.decode(String.self, forKey: .deviceName)
        platform = try container.decode(String.self, forKey: .platform)
        token = try container.decode(String.self, forKey: .token)
        key = try container.decode(Data.self, forKey: .key)
        // 早期版本可能没有 grantedAt；解码失败不阻断列表。
        if let date = try? container.decode(Date.self, forKey: .grantedAt) {
            grantedAt = date
        } else {
            grantedAt = Date(timeIntervalSince1970: 0)
        }
    }

    init(deviceId: String, deviceName: String, platform: String, token: String, key: Data, grantedAt: Date) {
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.platform = platform
        self.token = token
        self.key = key
        self.grantedAt = grantedAt
    }
}

/// 全部设备合并成一个钥匙串条目（与两步验证密钥同一模式：ad-hoc 重签名后最多授权一次）。
/// 非 final：测试用内存子类替换，不碰钥匙串。
class SyncDeviceRegistry {
    private let service = "app.luma.launcher.sync"
    private let account = "devices"
    private let lock = NSLock()

    func devices() -> [SyncPairedDevice] {
        lock.lock()
        defer { lock.unlock() }
        return loadDevices()
    }

    /// 已持锁时读取，避免 `register`/`revoke` 再次进入 `devices()` 造成自锁死。
    private func loadDevices() -> [SyncPairedDevice] {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data,
              let stored = try? JSONDecoder().decode([SyncPairedDevice].self, from: data) else {
            return []
        }
        return stored
    }

    func register(_ device: SyncPairedDevice) {
        lock.lock()
        defer { lock.unlock() }
        var updated = loadDevices()
        updated.removeAll { $0.deviceId == device.deviceId }
        updated.append(device)
        persist(updated)
    }

    func revoke(deviceId: String) {
        lock.lock()
        defer { lock.unlock() }
        var updated = loadDevices()
        updated.removeAll { $0.deviceId == deviceId }
        persist(updated)
    }

    /// token → 设备。撤销即从列表删除，此后 token 不再匹配。
    func device(matchingToken token: String) -> SyncPairedDevice? {
        devices().first { $0.token == token }
    }

    /// deviceId → 设备（Mac 发送文件时按目标设备取 token 与密钥）。
    func device(matchingDeviceId deviceId: String) -> SyncPairedDevice? {
        devices().first { $0.deviceId == deviceId }
    }

    private func persist(_ devices: [SyncPairedDevice]) {
        guard let data = try? JSONEncoder().encode(devices) else { return }
        let key: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        let status = SecItemUpdate(key as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if status == errSecItemNotFound {
            var item = key
            item[kSecValueData as String] = data
            SecItemAdd(item as CFDictionary, nil)
        }
    }
}

// MARK: - 配对会话

/// 一次「展示二维码等手机来连」的会话。密钥经屏幕光学通道传给手机，网络上只出现
/// HMAC proof（协议 §2）。会话 10 分钟过期，失败尝试限速。
final class SyncPairingSession {
    static let validityInterval: TimeInterval = 600
    static let maximumAttemptsPerMinute = 5

    private let lock = NSLock()
    private let key: Data
    /// 会话创建时刻。二维码有效期与设置页剩余时间都从它推算，
    /// 重建展示（切页、刷新界面）不会把倒计时重置成 10 分钟。
    let createdAt: Date
    private var failures: [Date] = []

    init(createdAt: Date = Date()) {
        self.createdAt = createdAt
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        key = Data(bytes)
    }

    /// 配对密钥（注册设备时写进钥匙串，此后派生会话密钥）。
    var pairingKey: Data {
        lock.lock()
        defer { lock.unlock() }
        return key
    }

    /// 会话过期时刻（基于 `createdAt`，不是展示/重建时刻）。
    var expiresAt: Date {
        createdAt.addingTimeInterval(Self.validityInterval)
    }

    var isExpired: Bool {
        Date().timeIntervalSince(createdAt) > Self.validityInterval
    }

    /// 配对二维码内容。host/port 在服务真正开始监听后才知道。
    func qrPayload(host: String, port: UInt16, macDeviceId: String) -> String {
        var components = URLComponents()
        components.scheme = "luma"
        components.host = "pair"
        components.queryItems = [
            URLQueryItem(name: "v", value: "1"),
            URLQueryItem(name: "host", value: host),
            URLQueryItem(name: "port", value: String(port)),
            URLQueryItem(name: "key", value: key.base64URLEncodedString),
            URLQueryItem(name: "mac", value: macDeviceId),
        ]
        return components.url?.absoluteString ?? ""
    }

    /// 无相机场景的手动输入文本（地址 + 密钥 + Mac 设备 id，可整段复制）。
    /// 第三行不是冗余：Android 端要靠 macDeviceId 派生 AEAD 密钥（协议 §3）。
    func manualEntryText(host: String, port: UInt16, macDeviceId: String) -> String {
        "\(host):\(port)\n\(key.base64URLEncodedString)\nmac=\(macDeviceId)"
    }

    /// 校验手机发来的 proof。过期会话直接拒绝；连续失败限速。
    func verify(deviceId: String, deviceName: String, platform: String, proof: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !isExpired else { return false }

        let cutoff = Date().addingTimeInterval(-60)
        failures.removeAll { $0 < cutoff }
        guard failures.count < Self.maximumAttemptsPerMinute else { return false }

        let expected = SyncCrypto.pairingProof(key: key, deviceId: deviceId, deviceName: deviceName, platform: platform)
        guard let provided = Data.base64URLDecoded(proof), provided == expected else {
            failures.append(Date())
            return false
        }
        return true
    }
}

// MARK: - 本机局域网地址

/// 一个待选的 IPv4 接口地址（`SyncLocalAddress.preferredIPv4(from:)` 的输入，便于单测）。
struct SyncIPv4Candidate: Equatable {
    let interface: String
    let address: String
    let isActive: Bool
}

enum SyncLocalAddress {
    /// 只接受回环、RFC1918、链路本地、CGNAT 与 IPv6 ULA/链路本地地址。
    /// 监听器无法直接绑定到「局域网接口」，因此在 accept 阶段按对端地址过滤。
    static func isLocalNetwork(_ address: String) -> Bool {
        if address.contains(":") {
            let value = address.lowercased()
            if value == "::1" { return true }
            return value.hasPrefix("fe80:") || value.hasPrefix("fc") || value.hasPrefix("fd")
        }
        let parts = address.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4, parts.allSatisfy({ (0...255).contains($0) }) else { return false }
        switch (parts[0], parts[1]) {
        case (10, _), (127, _):
            return true
        case (172, 16...31):
            return true
        case (192, 168):
            return true
        case (169, 254):
            return true
        case (100, 64...127):
            return true
        default:
            return false
        }
    }

    /// 127.0.0.0/8。
    static func isLoopbackIPv4(_ address: String) -> Bool {
        let parts = address.split(separator: ".").compactMap { Int($0) }
        return parts.count == 4 && parts[0] == 127
    }

    /// 169.254.0.0/16。
    static func isLinkLocalIPv4(_ address: String) -> Bool {
        let parts = address.split(separator: ".").compactMap { Int($0) }
        return parts.count == 4 && parts[0] == 169 && parts[1] == 254
    }

    /// 发现/拨号对端时可用的地址：本地网段、非回环、非 scoped IPv6。
    /// 链路本地 IPv6（fe80::）缺少 scope 无法直接拨号，带 scope 又会被 `%` 排除，故直接跳过。
    static func isUsableDiscoveredHost(_ address: String) -> Bool {
        guard !address.isEmpty,
              !address.contains("%"),
              !address.contains(" "),
              isLocalNetwork(address) else { return false }
        if address.contains(":") {
            let lower = address.lowercased()
            if lower == "::1" || lower == "::" { return false }
            if lower.hasPrefix("fe80:") { return false }
            return true
        }
        return !isLoopbackIPv4(address)
    }

    /// 这些接口上的地址不作为局域网配对/传输地址：回环、VPN/隧道（utun/ipsec/ppp 等）、
    /// Apple P2P（awdl/llw）与虚拟机网卡。`bridge*` 可能是雷雳网桥等真实局域网，保留为「其他私网」。
    static func isIgnoredInterface(_ name: String) -> Bool {
        let ignoredPrefixes = [
            "lo", "utun", "ipsec", "ppp", "tun", "tap", "wg", "gif", "stf", "vti", "feth",
            "awdl", "llw", "vmenet", "vmnet", "zt", "tailscale",
        ]
        let lower = name.lowercased()
        return ignoredPrefixes.contains { lower.hasPrefix($0) }
    }

    /// 按候选排序选择本机局域网 IPv4：
    /// 活动 en* 私网非链路本地 → 活动其他私网 → 非活动私网 → 链路本地；
    /// 跳过回环/公网/VPN/虚拟接口，同级按接口名、地址字典序保证确定性。
    static func preferredIPv4(from candidates: [SyncIPv4Candidate]) -> String? {
        var best: (tier: Int, name: String, address: String)?
        for candidate in candidates {
            guard !isIgnoredInterface(candidate.interface),
                  isLocalNetwork(candidate.address),
                  !isLoopbackIPv4(candidate.address) else { continue }
            let isEN = candidate.interface.lowercased().hasPrefix("en")
            let isLinkLocal = isLinkLocalIPv4(candidate.address)
            let tier: Int
            switch (candidate.isActive, isEN, isLinkLocal) {
            case (true, true, false): tier = 0
            case (true, false, false): tier = 1
            case (false, true, false): tier = 2
            case (false, false, false): tier = 3
            case (true, true, true): tier = 4
            case (true, false, true): tier = 5
            case (false, true, true): tier = 6
            case (false, false, true): tier = 7
            }
            let key = (tier: tier, name: candidate.interface.lowercased(), address: candidate.address)
            if let current = best {
                if key.tier < current.tier
                    || (key.tier == current.tier && (key.name < current.name
                        || (key.name == current.name && key.address < current.address))) {
                    best = key
                }
            } else {
                best = key
            }
        }
        return best?.address
    }

    /// 取当前可用的局域网 IPv4（优先活动的 en* 物理网卡私网地址）。
    /// 拿不到时返回 nil，由调用方降级展示。
    static func ipv4() -> String? {
        var interfaces: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&interfaces) == 0, let first = interfaces else { return nil }
        defer { freeifaddrs(first) }

        var candidates: [SyncIPv4Candidate] = []
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            defer { cursor = current.pointee.ifa_next }
            guard let socket = current.pointee.ifa_addr, socket.pointee.sa_family == UInt8(AF_INET) else { continue }
            let name = String(cString: current.pointee.ifa_name)
            guard let address = nameAddress(socket) else { continue }
            let flags = current.pointee.ifa_flags
            let isActive = (flags & UInt32(IFF_UP)) != 0 && (flags & UInt32(IFF_RUNNING)) != 0
            candidates.append(SyncIPv4Candidate(interface: name, address: address, isActive: isActive))
        }
        return preferredIPv4(from: candidates)
    }

    private static func nameAddress(_ socket: UnsafeMutablePointer<sockaddr>) -> String? {
        var target = socket.pointee
        var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let result = withUnsafePointer(to: &target) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getnameinfo($0, socklen_t(MemoryLayout<sockaddr>.size), &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST)
            }
        }
        guard result == 0 else { return nil }
        return String(cString: hostname)
    }
}
