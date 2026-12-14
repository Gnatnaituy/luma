import Foundation
import Network

// MARK: - 发现日志

/// 发现/监听相关日志统一带 `[LumaSync]` 前缀，便于现场用 Console 或
/// `log stream --predicate 'eventMessage CONTAINS "LumaSync"'` 过滤。
enum SyncLog {
    static func info(_ message: String) {
        NSLog("%@", "[LumaSync] \(message)")
    }

    static func error(_ message: String) {
        NSLog("%@", "[LumaSync][error] \(message)")
    }
}

// MARK: - DNS-SD 契约（docs/sync-protocol.md §1）

enum SyncBonjourRole: String {
    case mac
    case android
}

/// 一次 Bonjour 解析结果的纯值形态：Android 传输服务的 deviceId + 可拨号 IP + 端口。
struct DiscoveredEndpoint: Equatable {
    let deviceId: String
    let ip: String
    let port: Int
}

/// `_luma._tcp` 的 DNS-SD 契约：
/// - 实例名 `Luma-<deviceId 前 8 位>`（仅展示/稳定引用，身份判定永远看 TXT `id`）；
/// - TXT：`txtvers=1`、`v=1`、`proto=1`、`id=<deviceId>`、`role=mac|android`；
/// - 端口由 SRV 携带，不写 TXT；TXT 不含任何密钥。
enum SyncBonjour {
    /// 广播用的服务类型（`NWListener.Service.type` 不带结尾点）。
    static let serviceType = "_luma._tcp"
    /// 浏览用的服务类型与域（`NetServiceBrowser` 要求带结尾点）。
    static let browseType = "_luma._tcp."
    static let browseDomain = "local."

    static let txtVersionKey = "txtvers"
    static let protocolVersionKey = "v"
    static let protocolIdentifierKey = "proto"
    static let deviceIdKey = "id"
    static let roleKey = "role"

    static let txtVersion = "1"
    static let protocolVersion = "1"
    static let protocolIdentifier = "1"

    /// 实例名：`Luma-<deviceId 前 8 位>`。
    static func serviceName(deviceId: String) -> String {
        "Luma-\(deviceId.prefix(8))"
    }

    /// 广播用 TXT 字典（顺序无关；不含端口，不含密钥）。
    static func txtEntries(deviceId: String, role: SyncBonjourRole) -> [String: String] {
        [
            txtVersionKey: txtVersion,
            protocolVersionKey: protocolVersion,
            protocolIdentifierKey: protocolIdentifier,
            deviceIdKey: deviceId,
            roleKey: role.rawValue,
        ]
    }

    /// 广播用 TXT 记录（交给 `NWListener.Service`）。
    static func txtRecord(deviceId: String, role: SyncBonjourRole) -> NWTXTRecord {
        NWTXTRecord(txtEntries(deviceId: deviceId, role: role))
    }

    /// DNS-SD TXT 的 wire 格式（长度前缀条目）。广播由 `NWTXTRecord` 直接编码，
    /// 这里暴露同一份数据供单测在不启动 Bonjour 的情况下验证解析。
    static func txtData(deviceId: String, role: SyncBonjourRole) -> Data {
        txtRecord(deviceId: deviceId, role: role).data
    }

    /// 解析 DNS-SD TXT wire 数据（`NetService.txtRecordData()` / `NWTXTRecord.data`）。
    /// 容错：空条目、非 UTF-8 条目、没有 `=` 的条目、截断的尾部都跳过而不崩溃；
    /// key 统一小写（DNS-SD 规定 key 大小写不敏感），重复 key 后者覆盖前者。
    static func parseTXT(_ data: Data?) -> SyncBonjourTXT {
        guard let data, !data.isEmpty else { return .empty }
        let bytes = [UInt8](data)
        var entries: [String: String] = [:]
        var index = 0
        while index < bytes.count {
            let length = Int(bytes[index])
            index += 1
            guard length > 0 else { continue }
            guard index + length <= bytes.count else { break }
            let slice = bytes[index..<(index + length)]
            index += length
            guard let item = String(bytes: slice, encoding: .utf8),
                  let equals = item.firstIndex(of: "=") else { continue }
            let key = item[..<equals].trimmingCharacters(in: .whitespaces).lowercased()
            let value = String(item[item.index(after: equals)...]).trimmingCharacters(in: .whitespaces)
            guard !key.isEmpty else { continue }
            entries[key] = value
        }
        return SyncBonjourTXT(entries: entries)
    }

    /// 判断一个已解析的 `_luma._tcp` 服务是否是「钥匙串里已配对 Android 设备」的传输服务。
    /// 身份只看 TXT `id`（必须命中已配对 deviceId），`role` 缺省或为 `android`；
    /// 绝不使用实例名做身份判定。命中返回 deviceId，否则 nil。
    static func androidDeviceId(in txt: SyncBonjourTXT, pairedDeviceIds: Set<String>) -> String? {
        guard let deviceId = txt.deviceId, pairedDeviceIds.contains(deviceId) else { return nil }
        guard txt.role == nil || txt.role == SyncBonjourRole.android.rawValue else { return nil }
        return deviceId
    }
}

/// 解析后的 `_luma._tcp` TXT 内容（未知字段保留原样，便于前向兼容与排查）。
struct SyncBonjourTXT: Equatable {
    let entries: [String: String]

    init(entries: [String: String] = [:]) {
        self.entries = entries
    }

    static let empty = SyncBonjourTXT()

    var txtvers: Int? { entries[SyncBonjour.txtVersionKey].flatMap(Int.init) }
    /// 协议版本（TXT key `v`）。
    var protocolVersion: Int? { entries[SyncBonjour.protocolVersionKey].flatMap(Int.init) }
    var proto: Int? { entries[SyncBonjour.protocolIdentifierKey].flatMap(Int.init) }
    var deviceId: String? { entries[SyncBonjour.deviceIdKey].flatMap { $0.isEmpty ? nil : $0 } }
    /// 小写后的 role。未知角色保留原值，避免被误当成「缺省」而放行。
    var role: String? { entries[SyncBonjour.roleKey].flatMap { $0.isEmpty ? nil : $0.lowercased() } }
    var parsedRole: SyncBonjourRole? { role.flatMap(SyncBonjourRole.init(rawValue:)) }
}

// MARK: - 发现地址选择（sockaddr → 可拨号 IP）

extension SyncBonjour {
    /// 把 `NetService.addresses` 里的 sockaddr 数据转成 IP 文本。
    /// 支持 AF_INET / AF_INET6（v4-mapped 还原为点分 IPv4）；IPv6 若带 scope id
    /// 会附带 `%<scope>`，后续校验会跳过这类 scoped 地址。
    static func ipAddress(fromSockaddrData data: Data) -> String? {
        let bytes = [UInt8](data)
        guard bytes.count >= 2 else { return nil }
        // Darwin 的 sockaddr：sa_len 在 [0]，sa_family 在 [1]。
        switch Int32(bytes[1]) {
        case AF_INET:
            guard bytes.count >= 8 else { return nil }
            return "\(bytes[4]).\(bytes[5]).\(bytes[6]).\(bytes[7])"
        case AF_INET6:
            guard bytes.count >= 24 else { return nil }
            let addressBytes = Array(bytes[8..<24])
            // v4-mapped（::ffff:a.b.c.d）：还原成点分 IPv4，避免被当成不可用的 IPv6。
            if addressBytes[0..<10].allSatisfy({ $0 == 0 }),
               addressBytes[10] == 0xff, addressBytes[11] == 0xff {
                return "\(addressBytes[12]).\(addressBytes[13]).\(addressBytes[14]).\(addressBytes[15])"
            }
            var address = in6_addr()
            withUnsafeMutableBytes(of: &address) { destination in
                for offset in 0..<16 {
                    destination[offset] = addressBytes[offset]
                }
            }
            var text = [CChar](repeating: 0, count: Int(INET6_ADDRSTRLEN))
            let formatted = withUnsafePointer(to: &address) { pointer in
                pointer.withMemoryRebound(to: CChar.self, capacity: 16) { raw in
                    inet_ntop(AF_INET6, raw, &text, socklen_t(INET6_ADDRSTRLEN))
                }
            }
            guard formatted != nil else { return nil }
            var value = String(cString: text)
            // sockaddr_in6.sin6_scope_id 在 [24..<28]；非 0 即 scoped（通常是链路本地）。
            if bytes.count >= 28 {
                let scope = UInt32(bytes[24])
                    | (UInt32(bytes[25]) << 8)
                    | (UInt32(bytes[26]) << 16)
                    | (UInt32(bytes[27]) << 24)
                if scope != 0 { value += "%\(scope)" }
            }
            return value
        default:
            return nil
        }
    }

    /// 发现地址的优先级（与 Android 端 `LanDiscovery.hostRank` 对齐）：
    /// IPv4 私网/CGNAT 非链路本地（0）→ IPv6 ULA（1）→ IPv4 链路本地（2）。
    /// 回环、公网、scoped/链路本地 IPv6 返回 nil（跳过）。
    static func addressRank(_ address: String) -> Int? {
        guard SyncLocalAddress.isUsableDiscoveredHost(address) else { return nil }
        if address.contains(":") { return 1 }
        return SyncLocalAddress.isLinkLocalIPv4(address) ? 2 : 0
    }

    /// 从一组 sockaddr 数据中选择最合适的对端 IP。
    /// 非链路本地私网 IPv4 优先，其次 IPv6 ULA，最后 IPv4 链路本地；跳过 scoped IPv6
    /// （含 `%`）与回环；结果再经 `SyncLocalAddress.isUsableDiscoveredHost` 复核。
    /// 同级保留先出现的地址。
    static func preferredAddress(fromSockaddrData records: [Data]) -> String? {
        var best: (rank: Int, index: Int, address: String)?
        for (index, record) in records.enumerated() {
            guard let address = ipAddress(fromSockaddrData: record),
                  let rank = addressRank(address) else { continue }
            if let current = best {
                if rank < current.rank {
                    best = (rank, index, address)
                }
            } else {
                best = (rank, index, address)
            }
        }
        return best?.address
    }
}

// MARK: - Android 传输服务发现

/// 用 Foundation `NetServiceBrowser`/`NetService` 浏览 `_luma._tcp.`（`local.`），
/// 按 TXT `id` 匹配钥匙串已配对设备，解析 Android 传输服务的 IP + 端口。
///
/// - 只把 `role` 缺省或为 `android`、且 `id` 命中已配对 deviceId 的服务交给上层；
///   实例名不参与身份判定；
/// - 广播里的端口在 SRV 中（`NetService.port`），TXT 不放端口与密钥；
/// - 服务移除时若曾经解析出端点，回调 `onEndpointRemoved`，由 `TransferManager`
///   仅在当前端点来源为 discovery 时清理；
/// - 所有回调都在主线程（browser/service 都调度到 `.main` 的 `.common` mode）。
@MainActor
final class AndroidEndpointDiscovery: NSObject, @MainActor NetServiceBrowserDelegate, @MainActor NetServiceDelegate {
    private struct ServiceState {
        var service: NetService
        var resolved: DiscoveredEndpoint?
        var isResolving: Bool
    }

    private let pairedDeviceIds: @MainActor () -> Set<String>
    private let onEndpoint: @MainActor (DiscoveredEndpoint) -> Void
    private let onEndpointRemoved: @MainActor (DiscoveredEndpoint) -> Void
    private var browser: NetServiceBrowser?
    /// 以「实例名|类型|域」为 key 跟踪已发现服务；`resolved` 记录最近一次成功解析的端点。
    private var services: [String: ServiceState] = [:]

    init(
        pairedDeviceIds: @escaping @MainActor () -> Set<String>,
        onEndpoint: @escaping @MainActor (DiscoveredEndpoint) -> Void,
        onEndpointRemoved: @escaping @MainActor (DiscoveredEndpoint) -> Void
    ) {
        self.pairedDeviceIds = pairedDeviceIds
        self.onEndpoint = onEndpoint
        self.onEndpointRemoved = onEndpointRemoved
        super.init()
    }

    // MARK: 生命周期

    func start() {
        guard browser == nil else { return }
        let browser = NetServiceBrowser()
        browser.delegate = self
        browser.schedule(in: .main, forMode: .common)
        browser.searchForServices(ofType: SyncBonjour.browseType, inDomain: SyncBonjour.browseDomain)
        self.browser = browser
        SyncLog.info("discovery browsing \(SyncBonjour.browseType) in \(SyncBonjour.browseDomain)")
    }

    func stop() {
        browser?.stop()
        browser?.remove(from: .main, forMode: .common)
        browser?.delegate = nil
        browser = nil
        for state in services.values {
            state.service.delegate = nil
            state.service.stop()
            state.service.remove(from: .main, forMode: .common)
        }
        services.removeAll()
        SyncLog.info("discovery stopped")
    }

    // MARK: NetServiceBrowserDelegate

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        let key = Self.serviceKey(service)
        let txt = SyncBonjour.parseTXT(service.txtRecordData())
        // browse 结果通常已带 TXT：能提前排除的就别浪费一次 resolve。
        if let role = txt.role, role != SyncBonjourRole.android.rawValue {
            SyncLog.info("skip service \(service.name): role=\(role)")
            return
        }
        if let deviceId = txt.deviceId, !pairedDeviceIds().contains(deviceId) {
            SyncLog.info("skip service \(service.name): id=\(deviceId) not paired")
            return
        }
        // TXT 可能尚未随 browse 结果返回：先 resolve，解析后再严格匹配 TXT。
        var state = services[key] ?? ServiceState(service: service, resolved: nil, isResolving: false)
        state.service = service
        state.isResolving = true
        services[key] = state
        service.delegate = self
        service.schedule(in: .main, forMode: .common)
        service.resolve(withTimeout: 5)
        SyncLog.info("resolving service \(service.name) type=\(service.type) domain=\(service.domain)")
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        let key = Self.serviceKey(service)
        guard let state = services.removeValue(forKey: key) else {
            SyncLog.info("service removed (untracked): \(service.name)")
            return
        }
        state.service.delegate = nil
        state.service.stop()
        if let endpoint = state.resolved {
            SyncLog.info("service removed: deviceId=\(endpoint.deviceId) ip=\(endpoint.ip) port=\(endpoint.port)")
            onEndpointRemoved(endpoint)
        } else {
            SyncLog.info("service removed before resolve: \(service.name)")
        }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        SyncLog.error("discovery search failed: \(errorDict)")
    }

    // MARK: NetServiceDelegate

    func netServiceDidResolveAddress(_ sender: NetService) {
        let key = Self.serviceKey(sender)
        guard var state = services[key], state.service === sender else {
            // 服务在 resolve 期间被移除/被新一轮 didFind 替换（或已 stop）：忽略迟到回调。
            sender.delegate = nil
            sender.stop()
            return
        }
        let txt = SyncBonjour.parseTXT(sender.txtRecordData())
        guard let deviceId = SyncBonjour.androidDeviceId(in: txt, pairedDeviceIds: pairedDeviceIds()) else {
            SyncLog.info("resolved service \(sender.name) ignored: id=\(txt.deviceId ?? "-") role=\(txt.role ?? "-")")
            state.isResolving = false
            services[key] = state
            sender.delegate = nil
            sender.stop()
            return
        }
        let port = sender.port
        guard (1...65535).contains(port) else {
            SyncLog.error("resolved service \(sender.name) ignored: invalid port \(port)")
            state.isResolving = false
            services[key] = state
            sender.delegate = nil
            sender.stop()
            return
        }
        guard let ip = SyncBonjour.preferredAddress(fromSockaddrData: sender.addresses ?? []) else {
            SyncLog.error("resolved service \(sender.name) ignored: no usable address (count=\(sender.addresses?.count ?? 0))")
            state.isResolving = false
            services[key] = state
            sender.delegate = nil
            sender.stop()
            return
        }
        let endpoint = DiscoveredEndpoint(deviceId: deviceId, ip: ip, port: port)
        state.resolved = endpoint
        state.isResolving = false
        services[key] = state
        SyncLog.info("discovered android deviceId=\(deviceId) ip=\(ip) port=\(port) service=\(sender.name) host=\(sender.hostName ?? "-")")
        onEndpoint(endpoint)
        // 已拿到可用地址：不再需要该 NetService 继续解析（后续变化由浏览器的
        // didRemove/didFind 或下一轮解析驱动）。保留 service 引用供移除时清理。
        sender.delegate = nil
    }

    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        SyncLog.error("resolve failed for \(sender.name): \(errorDict)")
        sender.delegate = nil
        let key = Self.serviceKey(sender)
        guard let state = services[key], state.service === sender, state.isResolving else { return }
        services[key]?.isResolving = false
        // 解析失败：若该服务此前解析出过端点，清掉 discovery 端点（sync 缓存保留并回退）。
        // 本次从未成功解析过则没有可清的端点；浏览器之后会通过 didRemove/didFind 驱动状态。
        guard let endpoint = state.resolved else { return }
        services[key]?.resolved = nil
        SyncLog.info("resolve failed, clearing discovered endpoint: deviceId=\(endpoint.deviceId) ip=\(endpoint.ip) port=\(endpoint.port)")
        onEndpointRemoved(endpoint)
    }

    // MARK: 工具

    /// 服务在浏览器内的稳定标识（name/type/domain 组合）；身份判定仍然只看 TXT id。
    private static func serviceKey(_ service: NetService) -> String {
        "\(service.name)|\(service.type)|\(service.domain)"
    }
}
