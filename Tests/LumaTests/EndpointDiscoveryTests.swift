import Foundation
import Network
import Testing

@testable import Luma

// MARK: - DNS-SD 契约（TXT / 实例名 / 匹配）

@Suite
struct SyncBonjourContractTests {
    private let macId = "aaaaaaaa-0000-0000-0000-000000000001"
    private let androidId = "bbbbbbbb-0000-0000-0000-000000000002"
    private let secondAndroidId = "cccccccc-0000-0000-0000-000000000003"

    @Test
    func contractConstants() {
        #expect(SyncBonjour.serviceType == "_luma._tcp")
        #expect(SyncBonjour.browseType == "_luma._tcp.")
        #expect(SyncBonjour.browseDomain == "local.")
        // 固定端口：Mac 优先监听 47821，Android/旧缓存可预期同一端口。
        #expect(SyncServer.preferredPort == 47821)
        #expect(NWEndpoint.Port(rawValue: SyncServer.preferredPort) != nil)
    }

    @Test
    func serviceNameUsesFirstEightCharactersOfDeviceId() {
        #expect(SyncBonjour.serviceName(deviceId: macId) == "Luma-aaaaaaaa")
        #expect(SyncBonjour.serviceName(deviceId: androidId) == "Luma-bbbbbbbb")
        #expect(SyncBonjour.serviceName(deviceId: "0123456789abcdef") == "Luma-01234567")
        #expect(SyncBonjour.serviceName(deviceId: "abc") == "Luma-abc")
        #expect(SyncBonjour.serviceName(deviceId: "") == "Luma-")
    }

    @Test
    func macTXTEntriesMatchContractAndCarryNoSecretsOrPort() {
        let entries = SyncBonjour.txtEntries(deviceId: macId, role: .mac)
        #expect(entries == [
            "txtvers": "1",
            "v": "1",
            "proto": "1",
            "id": macId,
            "role": "mac",
        ])
        #expect(Set(entries.keys) == ["txtvers", "v", "proto", "id", "role"])
        // 端口由 SRV 携带，TXT 不写 port；也不允许出现密钥/token 一类字段。
        #expect(entries["port"] == nil)
        #expect(entries["key"] == nil)
        #expect(entries["token"] == nil)
        #expect(entries["secret"] == nil)
    }

    @Test
    func androidTXTRecordEncodesAndRoundTrips() {
        let entries = SyncBonjour.txtEntries(deviceId: androidId, role: .android)
        #expect(entries["role"] == "android")
        #expect(entries["id"] == androidId)

        let record = SyncBonjour.txtRecord(deviceId: androidId, role: .android)
        #expect(record.dictionary == entries)

        // wire 格式解析回来的字段与广播值一致，端口不在 TXT。
        let parsed = SyncBonjour.parseTXT(record.data)
        #expect(parsed.txtvers == 1)
        #expect(parsed.protocolVersion == 1)
        #expect(parsed.proto == 1)
        #expect(parsed.deviceId == androidId)
        #expect(parsed.role == "android")
        #expect(parsed.parsedRole == .android)
        #expect(parsed.entries["port"] == nil)
        #expect(parsed.entries == entries)
    }

    @Test
    func parseTXTWireData() {
        let wire = Self.wireTXT([
            "txtvers": "1",
            "v": "1",
            "proto": "1",
            "id": androidId,
            "role": "android",
            // 即使对端误把端口写进 TXT，解析也只保留在 entries，匹配与连接都不使用它。
            "port": "45678",
        ])
        let parsed = SyncBonjour.parseTXT(wire)
        #expect(parsed.txtvers == 1)
        #expect(parsed.protocolVersion == 1)
        #expect(parsed.proto == 1)
        #expect(parsed.deviceId == androidId)
        #expect(parsed.role == "android")
        #expect(parsed.entries["port"] == "45678")
    }

    @Test
    func parseTXTHandlesMalformedDataWithoutCrashing() {
        #expect(SyncBonjour.parseTXT(nil) == .empty)
        #expect(SyncBonjour.parseTXT(Data()) == .empty)
        #expect(SyncBonjour.parseTXT(Data([0, 0, 0])) == .empty)

        // 尾部截断：长度字节声称 20 字节但只剩 3 字节；前面的合法条目仍被解析。
        var truncated = Self.wireTXT(["txtvers": "1", "id": androidId])
        truncated.append(contentsOf: [20, 0x61, 0x3d, 0x62])
        let parsedTruncated = SyncBonjour.parseTXT(truncated)
        #expect(parsedTruncated.txtvers == 1)
        #expect(parsedTruncated.deviceId == androidId)

        // 空条目 / 无等号条目 / 非 UTF-8 条目 / 空 key 都跳过。
        var junk = Data([0])
        junk.append(Self.wireEntry("noequals"))
        junk.append(Self.wireEntry("=emptykey"))
        junk.append(contentsOf: [2, 0xff, 0xfe])
        junk.append(Self.wireEntry("role=android"))
        let parsedJunk = SyncBonjour.parseTXT(junk)
        #expect(parsedJunk.role == "android")
        #expect(parsedJunk.entries.count == 1)
        #expect(parsedJunk.deviceId == nil)

        // key 大小写不敏感、值两侧空白被裁掉。
        let loose = Self.wireTXT(["TxtVers": " 1 ", "ID": androidId, "Role": " Android "])
        let parsedLoose = SyncBonjour.parseTXT(loose)
        #expect(parsedLoose.txtvers == 1)
        #expect(parsedLoose.deviceId == androidId)
        #expect(parsedLoose.role == "android")
        #expect(parsedLoose.parsedRole == .android)
    }

    @Test
    func androidMatchingUsesTXTIdAndRoleOnly() {
        let paired: Set<String> = [androidId, secondAndroidId]

        // 正常：role=android + 已配对 id。
        let android = SyncBonjourTXT(entries: SyncBonjour.txtEntries(deviceId: androidId, role: .android))
        #expect(SyncBonjour.androidDeviceId(in: android, pairedDeviceIds: paired) == androidId)
        #expect(SyncBonjour.androidDeviceId(in: android, pairedDeviceIds: []) == nil)

        // role 缺省（旧端/兼容）也接受，只要 id 命中已配对设备。
        let missingRole = SyncBonjourTXT(entries: ["txtvers": "1", "v": "1", "proto": "1", "id": androidId])
        #expect(SyncBonjour.androidDeviceId(in: missingRole, pairedDeviceIds: paired) == androidId)

        // 本机 Mac 广播（role=mac）永远不当成 Android 传输服务。
        let mac = SyncBonjourTXT(entries: SyncBonjour.txtEntries(deviceId: androidId, role: .mac))
        #expect(SyncBonjour.androidDeviceId(in: mac, pairedDeviceIds: paired) == nil)

        // 未知 role 不能按「缺省」放行。
        let unknownRole = SyncBonjourTXT(entries: ["id": androidId, "role": "watch"])
        #expect(SyncBonjour.androidDeviceId(in: unknownRole, pairedDeviceIds: paired) == nil)

        // 未配对设备：即使服务名看起来像 Luma- 也不匹配（身份只看 TXT id，不看实例名）。
        let unpaired = SyncBonjourTXT(entries: SyncBonjour.txtEntries(
            deviceId: "dddddddd-0000-0000-0000-000000000004",
            role: .android
        ))
        #expect(SyncBonjour.androidDeviceId(in: unpaired, pairedDeviceIds: paired) == nil)

        // 缺少 id / 空 id 不匹配。
        let missingID = SyncBonjourTXT(entries: ["role": "android", "v": "1"])
        #expect(SyncBonjour.androidDeviceId(in: missingID, pairedDeviceIds: paired) == nil)
        let emptyID = SyncBonjourTXT(entries: ["role": "android", "id": ""])
        #expect(SyncBonjour.androidDeviceId(in: emptyID, pairedDeviceIds: paired) == nil)

        // 从广播 wire 数据一路解析 + 匹配。
        let wire = SyncBonjour.txtData(deviceId: androidId, role: .android)
        #expect(SyncBonjour.androidDeviceId(in: SyncBonjour.parseTXT(wire), pairedDeviceIds: paired) == androidId)

        // deviceId 是大小写敏感的全小写 UUID，不做归一化。
        let upper = SyncBonjourTXT(entries: ["id": androidId.uppercased(), "role": "android"])
        #expect(SyncBonjour.androidDeviceId(in: upper, pairedDeviceIds: paired) == nil)
    }

    // MARK: 测试侧独立的 TXT wire 编码器（不复用被测代码，避免自证）

    private static func wireEntry(_ text: String) -> Data {
        var data = Data([UInt8(text.utf8.count)])
        data.append(Data(text.utf8))
        return data
    }

    private static func wireTXT(_ entries: [String: String]) -> Data {
        var data = Data()
        for key in entries.keys.sorted() {
            data.append(wireEntry("\(key)=\(entries[key] ?? "")"))
        }
        return data
    }
}

// MARK: - 发现地址选择（sockaddr → IP）

@Suite
struct SyncDiscoveredAddressTests {
    @Test
    func decodesSockaddrIPv4AndIPv6() {
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Self.ipv4Sockaddr("192.168.1.23")) == "192.168.1.23")
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Self.ipv4Sockaddr("10.0.0.7")) == "10.0.0.7")
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Self.ipv6Sockaddr("fd12:3456:789a::1")) == "fd12:3456:789a::1")
        // v4-mapped IPv6 还原为点分 IPv4。
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Self.ipv6Sockaddr("::ffff:192.168.1.7")) == "192.168.1.7")
        // scoped IPv6 带上 `%scope`，后续会被跳过。
        let scoped = SyncBonjour.ipAddress(fromSockaddrData: Self.ipv6Sockaddr("fe80::1", scope: 4))
        #expect(scoped?.hasPrefix("fe80::1%") == true)

        // 截断/空/未知 family 返回 nil，不崩溃。
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Data()) == nil)
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Data([0, 2, 0, 0])) == nil)
        #expect(SyncBonjour.ipAddress(fromSockaddrData: Data([0, 99, 0, 0, 0, 0, 0, 0])) == nil)
    }

    @Test
    func prefersIPv4PrivateOverLinkLocalAndULA() {
        let records = [
            Self.ipv6Sockaddr("fd00::1"),
            Self.ipv4Sockaddr("169.254.10.20"),
            Self.ipv4Sockaddr("192.168.1.23"),
            Self.ipv6Sockaddr("fe80::1", scope: 4),
        ]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: records) == "192.168.1.23")
    }

    @Test
    func prefersIPv6ULAOverIPv4LinkLocal() {
        // 私网非链路本地（IPv6 ULA）优先于 IPv4 链路本地；排序与 Android 端 hostRank 一致。
        let mixed = [Self.ipv4Sockaddr("169.254.10.20"), Self.ipv6Sockaddr("fd00::1")]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: mixed) == "fd00::1")
        // 没有 ULA 时才用 IPv4 链路本地。
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: [Self.ipv4Sockaddr("169.254.10.20")]) == "169.254.10.20")
        // 只有 IPv6 ULA 时返回 ULA。
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: [Self.ipv6Sockaddr("fd00::1")]) == "fd00::1")
    }

    @Test
    func skipsLoopbackPublicAndScopedIPv6() {
        let records = [
            Self.ipv4Sockaddr("8.8.8.8"),
            Self.ipv4Sockaddr("203.0.113.5"),
            Self.ipv4Sockaddr("127.0.0.1"),
            Self.ipv6Sockaddr("::1"),
            Self.ipv6Sockaddr("fe80::1", scope: 4),
            Self.ipv6Sockaddr("2001:db8::1"),
            Self.ipv4Sockaddr("192.168.1.9"),
        ]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: records) == "192.168.1.9")

        // 只剩回环/公网/scoped IPv6 时返回 nil。
        let unusable = [
            Self.ipv4Sockaddr("8.8.8.8"),
            Self.ipv4Sockaddr("127.0.0.1"),
            Self.ipv6Sockaddr("::1"),
            Self.ipv6Sockaddr("fe80::1", scope: 4),
        ]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: unusable) == nil)

        // 未带 scope 的链路本地 IPv6 不可直接拨号，同样跳过。
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: [Self.ipv6Sockaddr("fe80::1")]) == nil)
    }

    @Test
    func tieBreaksKeepFirstUsableAddressAndHandleEmptyInput() {
        let records = [Self.ipv4Sockaddr("10.0.0.8"), Self.ipv4Sockaddr("192.168.1.9")]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: records) == "10.0.0.8")
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: []) == nil)
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: [Data([1, 2, 3])]) == nil)
    }

    @Test
    func cgnatAndLocalRangesAreUsableDiscoveredHosts() {
        // CGNAT（100.64/10）与私网同属可用本地网段；同级保留先出现的地址。
        let records = [Self.ipv4Sockaddr("100.64.1.2"), Self.ipv4Sockaddr("10.1.2.3")]
        #expect(SyncBonjour.preferredAddress(fromSockaddrData: records) == "100.64.1.2")

        #expect(SyncLocalAddress.isUsableDiscoveredHost("10.1.2.3"))
        #expect(SyncLocalAddress.isUsableDiscoveredHost("172.16.0.1"))
        #expect(SyncLocalAddress.isUsableDiscoveredHost("192.168.1.23"))
        #expect(SyncLocalAddress.isUsableDiscoveredHost("169.254.3.4"))
        #expect(SyncLocalAddress.isUsableDiscoveredHost("100.64.1.2"))
        #expect(SyncLocalAddress.isUsableDiscoveredHost("fd00::1"))

        #expect(!SyncLocalAddress.isUsableDiscoveredHost("8.8.8.8"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("203.0.113.5"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("127.0.0.1"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("::1"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("fe80::1"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("fe80::1%en0"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("fd00::1%en0"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("2001:db8::1"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost(""))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("not-an-ip"))
        #expect(!SyncLocalAddress.isUsableDiscoveredHost("192.168.1.23 "))
    }

    // MARK: 测试侧 sockaddr 构造

    private static func ipv4Sockaddr(_ address: String, port: UInt16 = 0) -> Data {
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        _ = inet_pton(AF_INET, address, &addr.sin_addr)
        return withUnsafeBytes(of: &addr) { Data($0) }
    }

    private static func ipv6Sockaddr(_ address: String, port: UInt16 = 0, scope: UInt32 = 0) -> Data {
        var addr = sockaddr_in6()
        addr.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
        addr.sin6_family = sa_family_t(AF_INET6)
        addr.sin6_port = port.bigEndian
        addr.sin6_scope_id = scope
        _ = inet_pton(AF_INET6, address, &addr.sin6_addr)
        return withUnsafeBytes(of: &addr) { Data($0) }
    }
}

// MARK: - 本机 IPv4 选择排序

@Suite
struct SyncLocalAddressSelectionTests {
    private func candidate(_ interface: String, _ address: String, active: Bool = true) -> SyncIPv4Candidate {
        SyncIPv4Candidate(interface: interface, address: address, isActive: active)
    }

    @Test
    func prefersActiveEnPrivateAddress() {
        let candidates = [
            candidate("utun3", "100.64.0.1"),
            candidate("bridge0", "10.0.0.5"),
            candidate("en0", "192.168.1.20"),
            candidate("en1", "169.254.3.4"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: candidates) == "192.168.1.20")
    }

    @Test
    func activeInterfaceAndPhysicalEnArePreferred() {
        // 活动 en1 胜过非活动 en0。
        let activeEn1 = [
            candidate("en0", "192.168.1.20", active: false),
            candidate("en1", "192.168.1.21"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: activeEn1) == "192.168.1.21")

        // 同为活动 en* 时按接口名稳定排序（en0 优先）。
        let bothActive = [
            candidate("en1", "192.168.1.21"),
            candidate("en0", "192.168.1.20"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: bothActive) == "192.168.1.20")

        // en* 私网胜过其他接口私网。
        let enOverBridge = [
            candidate("bridge0", "192.168.2.2"),
            candidate("en0", "192.168.1.20"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: enOverBridge) == "192.168.1.20")

        // 活动其他私网胜过非活动 en* 私网。
        let activeOther = [
            candidate("en0", "192.168.1.20", active: false),
            candidate("bridge0", "192.168.2.2"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: activeOther) == "192.168.2.2")
    }

    @Test
    func otherPrivateNetworkBeatsLinkLocal() {
        let enLinkLocalVsBridgePrivate = [
            candidate("en0", "169.254.1.2"),
            candidate("bridge0", "10.0.0.5"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: enLinkLocalVsBridgePrivate) == "10.0.0.5")

        let inactiveEnLinkLocalVsBridgePrivate = [
            candidate("en0", "169.254.1.2", active: false),
            candidate("bridge0", "10.0.0.5"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: inactiveEnLinkLocalVsBridgePrivate) == "10.0.0.5")
    }

    @Test
    func linkLocalIsLastResort() {
        let linkLocals = [
            candidate("bridge0", "169.254.2.2"),
            candidate("en0", "169.254.1.2"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: linkLocals) == "169.254.1.2")
        #expect(SyncLocalAddress.preferredIPv4(from: [candidate("en0", "169.254.1.2")]) == "169.254.1.2")
    }

    @Test
    func skipsPublicLoopbackAndVpnInterfaces() {
        let mixed = [
            candidate("en0", "203.0.113.10"),
            candidate("utun2", "100.64.0.9"),
            candidate("lo0", "127.0.0.1"),
            candidate("bridge0", "10.9.9.9"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: mixed) == "10.9.9.9")

        // 只剩公网/VPN/回环：返回 nil，而不是把 VPN 或公网地址写进二维码。
        let unusable = [
            candidate("en0", "203.0.113.10"),
            candidate("utun2", "10.0.0.9"),
            candidate("ipsec0", "192.168.50.2"),
            candidate("lo0", "127.0.0.1"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: unusable) == nil)

        // en* 上的回环地址同样跳过。
        #expect(SyncLocalAddress.preferredIPv4(from: [candidate("en0", "127.0.0.1")]) == nil)

        // Apple P2P 接口（awdl/llw）不当作局域网地址。
        let p2p = [candidate("awdl0", "169.254.5.5"), candidate("llw0", "169.254.6.6")]
        #expect(SyncLocalAddress.preferredIPv4(from: p2p) == nil)
        #expect(SyncLocalAddress.preferredIPv4(from: []) == nil)
    }

    @Test
    func sameInterfacePrefersPrivateOverLinkLocalAndSortsDeterministically() {
        let mixedAddresses = [
            candidate("en0", "169.254.1.2"),
            candidate("en0", "192.168.1.20"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: mixedAddresses) == "192.168.1.20")

        let sameInterface = [
            candidate("en0", "192.168.1.22"),
            candidate("en0", "192.168.1.20"),
        ]
        #expect(SyncLocalAddress.preferredIPv4(from: sameInterface) == "192.168.1.20")
    }

    @Test
    func ignoredInterfaceClassification() {
        for name in ["lo0", "utun0", "utun4", "ipsec0", "ppp0", "tun0", "tap0", "wg0", "awdl0", "llw0", "vmenet0", "vmnet1", "zt0", "tailscale0"] {
            #expect(SyncLocalAddress.isIgnoredInterface(name), "\(name) should be ignored")
        }
        for name in ["en0", "en1", "bridge0", "ap1", "anpi0"] {
            #expect(!SyncLocalAddress.isIgnoredInterface(name), "\(name) should be considered")
        }
    }

    @Test
    func ipv4SyscallResultIsUsable() {
        // 不假设测试机一定有局域网地址；若拿到，必须是可靠的私网 IPv4。
        if let address = SyncLocalAddress.ipv4() {
            #expect(SyncLocalAddress.isLocalNetwork(address))
            #expect(!SyncLocalAddress.isLoopbackIPv4(address))
            #expect(!address.contains(":"))
            #expect(!address.contains("%"))
        }
    }
}

// MARK: - 配对会话有效期

@Suite
struct SyncPairingSessionTests {
    private let macId = "aaaaaaaa-0000-0000-0000-000000000001"
    private let androidId = "bbbbbbbb-0000-0000-0000-000000000002"

    @Test
    func expiresAtIsDerivedFromCreationTime() {
        let createdAt = Date().addingTimeInterval(-30)
        let session = SyncPairingSession(createdAt: createdAt)
        #expect(session.createdAt == createdAt)
        #expect(session.expiresAt == createdAt.addingTimeInterval(SyncPairingSession.validityInterval))
        #expect(session.expiresAt.timeIntervalSince(createdAt) == 600)
        #expect(!session.isExpired)
    }

    @Test
    func expiresAtDoesNotResetOnRepeatedReads() {
        // 等价于设置页多次 rebuildPairingPresentation：过期时刻只跟 createdAt 走，
        // 不会在每次重建展示时重置成「从现在起 10 分钟」。
        let session = SyncPairingSession()
        let first = session.expiresAt
        let second = session.expiresAt
        #expect(first == second)
        #expect(first == session.createdAt.addingTimeInterval(SyncPairingSession.validityInterval))
        #expect(first.timeIntervalSinceNow <= SyncPairingSession.validityInterval)
        #expect(first.timeIntervalSinceNow > SyncPairingSession.validityInterval - 5)
    }

    @Test
    func expiryUsesCreatedAtNotDisplayTime() {
        let expired = SyncPairingSession(
            createdAt: Date().addingTimeInterval(-(SyncPairingSession.validityInterval + 1))
        )
        #expect(expired.isExpired)
        #expect(expired.expiresAt < Date())

        let justBeforeExpiry = SyncPairingSession(
            createdAt: Date().addingTimeInterval(-(SyncPairingSession.validityInterval - 5))
        )
        #expect(!justBeforeExpiry.isExpired)
        #expect(justBeforeExpiry.expiresAt > Date())
    }

    @Test
    func verifyAcceptsFreshProofAndRejectsExpiredSession() {
        let deviceName = "Pixel"
        let platform = "android"

        let fresh = SyncPairingSession()
        let freshProof = SyncCrypto.pairingProof(
            key: fresh.pairingKey,
            deviceId: androidId,
            deviceName: deviceName,
            platform: platform
        ).base64URLEncodedString
        #expect(fresh.verify(deviceId: androidId, deviceName: deviceName, platform: platform, proof: freshProof))
        // 错误 proof 仍被拒绝。
        #expect(!fresh.verify(deviceId: androidId, deviceName: deviceName, platform: platform, proof: "AAAA"))

        // 同一密钥生成的合法 proof，会话过期后必须拒绝。
        let expired = SyncPairingSession(
            createdAt: Date().addingTimeInterval(-(SyncPairingSession.validityInterval + 1))
        )
        let expiredProof = SyncCrypto.pairingProof(
            key: expired.pairingKey,
            deviceId: androidId,
            deviceName: deviceName,
            platform: platform
        ).base64URLEncodedString
        #expect(!expired.verify(deviceId: androidId, deviceName: deviceName, platform: platform, proof: expiredProof))
    }

    @Test
    func qrPayloadAndManualEntryKeepInitialAddress() {
        // QR / 手动文本仍带「初始地址 + 端口」：发现不可用时作为回退。
        let session = SyncPairingSession()
        let payload = session.qrPayload(host: "192.168.1.20", port: 47821, macDeviceId: macId)
        #expect(payload.hasPrefix("luma://pair?"))
        let components = URLComponents(string: payload)
        let items = Dictionary(
            uniqueKeysWithValues: (components?.queryItems ?? []).map { ($0.name, $0.value ?? "") }
        )
        #expect(items["v"] == "1")
        #expect(items["host"] == "192.168.1.20")
        #expect(items["port"] == "47821")
        #expect(items["mac"] == macId)
        #expect(items["key"] == session.pairingKey.base64URLEncodedString)

        let manual = session.manualEntryText(host: "192.168.1.20", port: 47821, macDeviceId: macId)
        let lines = manual.components(separatedBy: "\n")
        #expect(lines.count == 3)
        #expect(lines[0] == "192.168.1.20:47821")
        #expect(lines[1] == session.pairingKey.base64URLEncodedString)
        #expect(lines[2] == "mac=\(macId)")
    }
}

// MARK: - 监听启动策略（固定端口回退 / 代际保护）

@Suite
struct SyncListenerLifecycleTests {
    @Test
    func startsOnFixedPortThenFallsBackOnce() {
        var lifecycle = SyncListenerLifecycle()
        #expect(lifecycle.generation == 0)

        let first = lifecycle.start(fixedPort: SyncServer.preferredPort)
        #expect(first.generation == 1)
        #expect(first.port == .fixed(47821))
        #expect(lifecycle.isUsingFallback == false)

        // 固定端口被占用/绑定失败：回退临时端口，代际推进。
        #expect(lifecycle.handleFailure(generation: first.generation) == .fallback(generation: 2, port: .ephemeral))
        #expect(lifecycle.generation == 2)
        #expect(lifecycle.isUsingFallback == true)
        #expect(lifecycle.handleReady(generation: 2) == .ready)

        // 临时端口也失败：上报失败，不再回退。
        #expect(lifecycle.handleFailure(generation: 2) == .failed)
        #expect(lifecycle.isUsingFallback == false)
        #expect(lifecycle.generation == 2)

        // 失败后重新 start：又从固定端口开始。
        let retry = lifecycle.start(fixedPort: SyncServer.preferredPort)
        #expect(retry.generation == 3)
        #expect(retry.port == .fixed(47821))
        #expect(lifecycle.isUsingFallback == false)
    }

    @Test
    func staleCallbacksFromOldListenerAreIgnored() {
        var lifecycle = SyncListenerLifecycle()
        let first = lifecycle.start(fixedPort: 47821)
        #expect(lifecycle.handleFailure(generation: first.generation) == .fallback(generation: 2, port: .ephemeral))

        // 旧 listener 的迟到 ready/failed/cancelled 都不影响新代际。
        #expect(lifecycle.handleReady(generation: first.generation) == .ignore)
        #expect(lifecycle.handleFailure(generation: first.generation) == .ignore)
        #expect(lifecycle.handleCancelled(generation: first.generation) == .ignore)
        #expect(lifecycle.generation == 2)
        #expect(lifecycle.isUsingFallback == true)
        #expect(lifecycle.handleReady(generation: 2) == .ready)
    }

    @Test
    func stopInvalidatesInFlightCallbacksAndPreventsFallback() {
        var lifecycle = SyncListenerLifecycle()
        let first = lifecycle.start(fixedPort: 47821)
        lifecycle.stop()
        let stoppedGeneration = lifecycle.generation
        #expect(stoppedGeneration > first.generation)
        #expect(lifecycle.isUsingFallback == false)

        // stop 之后旧 listener 的 failed 不会再触发回退/失败上报，ready/cancelled 也被忽略。
        #expect(lifecycle.handleFailure(generation: first.generation) == .ignore)
        #expect(lifecycle.handleReady(generation: first.generation) == .ignore)
        #expect(lifecycle.handleCancelled(generation: first.generation) == .ignore)
        #expect(lifecycle.generation == stoppedGeneration)

        // 重新 start 又从固定端口开始，旧代际彻底失效。
        let second = lifecycle.start(fixedPort: 47821)
        #expect(second.generation > stoppedGeneration)
        #expect(second.port == .fixed(47821))
        #expect(lifecycle.handleFailure(generation: first.generation) == .ignore)
        #expect(lifecycle.handleFailure(generation: second.generation) == .fallback(generation: second.generation + 1, port: .ephemeral))
    }

    @Test
    func stopAfterFallbackInvalidatesFallbackCallbacks() {
        var lifecycle = SyncListenerLifecycle()
        let first = lifecycle.start(fixedPort: 47821)
        #expect(lifecycle.handleFailure(generation: first.generation) == .fallback(generation: 2, port: .ephemeral))
        lifecycle.stop()
        #expect(lifecycle.generation == 3)
        #expect(lifecycle.isUsingFallback == false)
        // 回退后的临时 listener 迟到回调（包括 failed）被忽略，不会再次回退。
        #expect(lifecycle.handleFailure(generation: 2) == .ignore)
        #expect(lifecycle.handleReady(generation: 2) == .ignore)
        #expect(lifecycle.handleCancelled(generation: 2) == .ignore)
        #expect(lifecycle.generation == 3)
    }

    @Test
    func currentListenerCancellationAdvancesGeneration() {
        var lifecycle = SyncListenerLifecycle()
        let first = lifecycle.start(fixedPort: 47821)
        #expect(lifecycle.handleCancelled(generation: first.generation) == .cancelled)
        #expect(lifecycle.generation == first.generation + 1)
        #expect(lifecycle.isUsingFallback == false)
        // 已取消代际的迟到回调不再被接受。
        #expect(lifecycle.handleReady(generation: first.generation) == .ignore)
        #expect(lifecycle.handleFailure(generation: first.generation) == .ignore)
    }
}

// MARK: - 传输端点：发现写入 / 校验 / 移除 / 旧 JSON 兼容

@MainActor
@Suite
struct TransferEndpointDiscoveryTests {
    private struct Fixture {
        let defaults: UserDefaults
        let name: String
        let directory: URL

        init() {
            name = "app.luma.endpoint-tests." + UUID().uuidString
            defaults = UserDefaults(suiteName: name)!
            defaults.removePersistentDomain(forName: name)
            directory = FileManager.default.temporaryDirectory
                .appendingPathComponent("luma-endpoint-tests-\(UUID().uuidString)")
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }

        func dispose() {
            defaults.removePersistentDomain(forName: name)
            try? FileManager.default.removeItem(at: directory)
        }
    }

    private static let macId = "aaaaaaaa-0000-0000-0000-000000000001"
    private static let androidId = "bbbbbbbb-0000-0000-0000-000000000002"
    private static let secondAndroidId = "cccccccc-0000-0000-0000-000000000003"
    private static let unknownId = "dddddddd-0000-0000-0000-000000000004"

    private static let androidDevice = SyncPairedDevice(
        deviceId: androidId,
        deviceName: "Pixel",
        platform: "android",
        token: "test-token-1",
        key: Data((0..<32).map { UInt8($0) }),
        grantedAt: Date()
    )

    private static let secondDevice = SyncPairedDevice(
        deviceId: secondAndroidId,
        deviceName: "Pixel 2",
        platform: "android",
        token: "test-token-2",
        key: Data((32..<64).map { UInt8($0) }),
        grantedAt: Date()
    )

    private func makeManager(_ fixture: Fixture) -> TransferManager {
        TransferManager(
            defaults: fixture.defaults,
            registry: FixedSyncDeviceRegistry(devices: [Self.androidDevice, Self.secondDevice]),
            macDeviceId: Self.macId,
            destination: { fixture.directory },
            notifier: { _, _ in }
        )
    }

    private func target(_ manager: TransferManager, _ deviceId: String) -> TransferManager.SendTarget? {
        manager.sendTargets.first { $0.deviceId == deviceId }
    }

    private static func encodeEndpoints(_ endpoints: [String: TransferDeviceEndpoint]) throws -> Data {
        try JSONEncoder().encode(endpoints)
    }

    // MARK: 写入与持久化

    @Test
    func discoveredEndpointIsStoredPersistedAndOnline() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        let stored = target(manager, Self.androidId)?.endpoint
        #expect(stored?.ip == "192.168.1.23")
        #expect(stored?.port == 45678)
        #expect(stored?.source == "discovery")
        #expect(stored?.isDiscovered == true)
        #expect(target(manager, Self.androidId)?.isOnline == true)
        #expect(target(manager, Self.secondAndroidId)?.endpoint == nil)

        // 持久化后重建仍能读到，source 保留为 discovery。
        let reloaded = makeManager(fixture)
        #expect(target(reloaded, Self.androidId)?.endpoint?.ip == "192.168.1.23")
        #expect(target(reloaded, Self.androidId)?.endpoint?.port == 45678)
        #expect(target(reloaded, Self.androidId)?.endpoint?.source == "discovery")
        #expect(target(reloaded, Self.androidId)?.endpoint?.isDiscovered == true)
    }

    @Test
    func discoveredEndpointAcceptsLocalRangesAndPortBoundaries() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let valid: [(String, Int)] = [
            ("10.0.0.8", 40001),
            ("172.16.5.6", 40002),
            ("192.168.0.9", 40003),
            ("169.254.3.4", 40004),
            ("100.64.1.2", 40005),
            ("fd00::1", 40006),
            ("192.168.1.30", 65535),
            ("192.168.1.31", 1),
        ]
        for (ip, port) in valid {
            #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: ip, port: port), "accept \(ip):\(port)")
            #expect(target(manager, Self.androidId)?.endpoint?.ip == ip)
            #expect(target(manager, Self.androidId)?.endpoint?.port == port)
            #expect(target(manager, Self.androidId)?.endpoint?.source == "discovery")
        }
    }

    // MARK: 校验拒绝

    @Test
    func discoveredEndpointIgnoresUnknownDevice() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        #expect(!manager.noteDiscoveredEndpoint(deviceId: Self.unknownId, ip: "192.168.1.23", port: 45678))
        #expect(manager.sendTargets.allSatisfy { $0.endpoint == nil })
        // 未知设备不应被写进持久化。
        #expect(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey) == nil)
        let reloaded = makeManager(fixture)
        #expect(reloaded.sendTargets.allSatisfy { $0.endpoint == nil })
    }

    @Test
    func discoveredEndpointRejectsUnsafeAddressesAndPorts() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        let invalid: [(String, Int)] = [
            ("8.8.8.8", 45678),
            ("203.0.113.5", 45678),
            ("127.0.0.1", 45678),
            ("::1", 45678),
            ("fe80::1", 45678),
            ("fe80::1%en0", 45678),
            ("fd00::1%en0", 45678),
            ("2001:db8::1", 45678),
            ("", 45678),
            ("not-an-ip", 45678),
            ("192.168.1.23", 0),
            ("192.168.1.23", -1),
            ("192.168.1.23", 65536),
        ]
        for (ip, port) in invalid {
            #expect(!manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: ip, port: port), "reject \(ip):\(port)")
            #expect(target(manager, Self.androidId)?.endpoint == nil)
        }
        #expect(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey) == nil)

        // 非法更新不覆盖已有的合法端点。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(!manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "8.8.8.8", port: 1))
        #expect(!manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.99", port: 0))
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.23")
        #expect(target(manager, Self.androidId)?.endpoint?.port == 45678)
    }

    // MARK: 来源与同步缓存

    @Test
    func syncEndpointMarksSourceSyncAndDiscoveryCanRefresh() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        // 同步信封路径：来源标 sync。
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.isDiscovered == false)
        #expect(target(manager, Self.androidId)?.endpoint?.port == 30000)

        // 同步缓存刷新（例如 Android 重启传输服务后带来新的 transferPort）。
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.11", port: 30001)
        #expect(target(manager, Self.androidId)?.endpoint?.port == 30001)
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")

        // 发现端点覆盖并标记 discovery。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.12", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "discovery")
        #expect(target(manager, Self.androidId)?.endpoint?.port == 45678)
        // 发现端点不会清掉同步缓存：sync 仍是回退端点。
        #expect(target(manager, Self.androidId)?.fallbackEndpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint?.ip == "192.168.1.11")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint?.port == 30001)

        // 之后同步到达：来源回到 sync，并清掉发现条目（回退为空）。
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.13", port: 30002)
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.13")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint == nil)

        // 持久化 JSON 带 source 字段。
        let raw = try #require(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey))
        let decoded = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: raw)
        #expect(decoded[Self.androidId]?.source == "sync")
        #expect(decoded[Self.androidId]?.isDiscovered == false)
    }

    // MARK: 双来源共存与回退

    @Test
    func syncAndDiscoveryCoexistWithDiscoveryPrimaryAndSyncFallback() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))

        let resolved = try #require(target(manager, Self.androidId))
        // 新鲜的 discovery 是主端点；同步缓存保留为回退。
        #expect(resolved.endpoint?.source == "discovery")
        #expect(resolved.endpoint?.ip == "192.168.1.23")
        #expect(resolved.endpoint?.port == 45678)
        #expect(resolved.fallbackEndpoint?.source == "sync")
        #expect(resolved.fallbackEndpoint?.ip == "192.168.1.10")
        #expect(resolved.fallbackEndpoint?.port == 30000)
        #expect(resolved.isOnline == true)
        #expect(resolved.candidateEndpoints.map(\.source) == ["discovery", "sync"])
        #expect(resolved.candidateEndpoints.map(\.port) == [45678, 30000])

        // 两份分别持久化；旧 key 写「当前最佳端点」（discovery）用于降级兼容。
        let syncRaw = try #require(fixture.defaults.data(forKey: TransferManager.syncEndpointsStorageKey))
        let discoveryRaw = try #require(fixture.defaults.data(forKey: TransferManager.discoveryEndpointsStorageKey))
        let legacyRaw = try #require(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey))
        let syncStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: syncRaw)
        let discoveryStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: discoveryRaw)
        let legacyStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyRaw)
        #expect(syncStored[Self.androidId]?.port == 30000)
        #expect(syncStored[Self.androidId]?.source == "sync")
        #expect(discoveryStored[Self.androidId]?.port == 45678)
        #expect(discoveryStored[Self.androidId]?.source == "discovery")
        #expect(legacyStored[Self.androidId]?.port == 45678)
        #expect(legacyStored[Self.androidId]?.source == "discovery")

        // 重建后仍是 discovery 主端点 + sync 回退。
        let reloaded = makeManager(fixture)
        let reloadedTarget = try #require(target(reloaded, Self.androidId))
        #expect(reloadedTarget.endpoint?.source == "discovery")
        #expect(reloadedTarget.fallbackEndpoint?.source == "sync")
        #expect(reloadedTarget.fallbackEndpoint?.port == 30000)
    }

    @Test
    func syncArrivalClearsDiscoveryButKeepsSync() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)

        // 同步是更新鲜的权威地址：清掉发现条目，主端点只剩 sync，无回退。
        let resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "sync")
        #expect(resolved.endpoint?.ip == "192.168.1.10")
        #expect(resolved.endpoint?.port == 30000)
        #expect(resolved.fallbackEndpoint == nil)
        #expect(resolved.candidateEndpoints.count == 1)

        // discovery 存储已清空，旧 key 镜像为当前最佳（sync）。
        let discoveryRaw = try #require(fixture.defaults.data(forKey: TransferManager.discoveryEndpointsStorageKey))
        let discoveryStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: discoveryRaw)
        #expect(discoveryStored[Self.androidId] == nil)
        let legacyRaw = try #require(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey))
        let legacyStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyRaw)
        #expect(legacyStored[Self.androidId]?.source == "sync")
        #expect(legacyStored[Self.androidId]?.port == 30000)

        // 迟到的发现服务移除不会误删同步缓存。
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.port == 30000)
    }

    @Test
    func discoveryRemovalFallsBackToSyncEndpoint() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))

        // 发现服务消失：只删 discovery，sync 端点回退为主端点。
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        let resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "sync")
        #expect(resolved.endpoint?.ip == "192.168.1.10")
        #expect(resolved.endpoint?.port == 30000)
        #expect(resolved.fallbackEndpoint == nil)
        #expect(resolved.isOnline == true)

        // 重建后仍从 sync 存储读到回退端点；旧 key 镜像同步为当前最佳 sync。
        let reloaded = makeManager(fixture)
        #expect(target(reloaded, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(reloaded, Self.androidId)?.endpoint?.port == 30000)
        let legacyRaw = try #require(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey))
        let legacyStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyRaw)
        #expect(legacyStored[Self.androidId]?.port == 30000)
        #expect(legacyStored[Self.androidId]?.source == "sync")
    }

    @Test
    func endpointFreshnessSelectsPrimaryAndFallback() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let now = Date()
        let stale = now.addingTimeInterval(-(TransferLimits.endpointFreshnessSeconds + 60))
        let fresh = now.addingTimeInterval(-60)

        // 1) discovery 新鲜 + sync 过期：discovery 主端点，过期 sync 仍作为回退。
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.10", port: 30000, updatedAt: stale, source: "sync"),
        ]), forKey: TransferManager.syncEndpointsStorageKey)
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.23", port: 45678, updatedAt: fresh, source: "discovery"),
        ]), forKey: TransferManager.discoveryEndpointsStorageKey)
        var manager = makeManager(fixture)
        var resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "discovery")
        #expect(resolved.fallbackEndpoint?.source == "sync")
        #expect(resolved.isOnline == true)

        // 2) discovery 过期 + sync 新鲜：sync 成为主端点，过期的 discovery 作为回退（另一份且不同）。
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.10", port: 30000, updatedAt: fresh, source: "sync"),
        ]), forKey: TransferManager.syncEndpointsStorageKey)
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.23", port: 45678, updatedAt: stale, source: "discovery"),
        ]), forKey: TransferManager.discoveryEndpointsStorageKey)
        manager = makeManager(fixture)
        resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "sync")
        #expect(resolved.fallbackEndpoint?.source == "discovery")
        #expect(resolved.isOnline == true)

        // 3) 两份都过期：仍优先 sync（最近成功端点），在线状态为离线。
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.10", port: 30000, updatedAt: stale, source: "sync"),
        ]), forKey: TransferManager.syncEndpointsStorageKey)
        fixture.defaults.set(try Self.encodeEndpoints([
            Self.androidId: TransferDeviceEndpoint(ip: "192.168.1.23", port: 45678, updatedAt: stale, source: "discovery"),
        ]), forKey: TransferManager.discoveryEndpointsStorageKey)
        manager = makeManager(fixture)
        resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "sync")
        #expect(resolved.fallbackEndpoint?.source == "discovery")
        #expect(resolved.isOnline == false)

        // 4) 只有过期的 discovery（没有 sync）：仍展示该端点但状态离线，无回退。
        fixture.defaults.removeObject(forKey: TransferManager.syncEndpointsStorageKey)
        manager = makeManager(fixture)
        resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "discovery")
        #expect(resolved.fallbackEndpoint == nil)
        #expect(resolved.isOnline == false)
    }

    @Test
    func sameAddressInBothSourcesHasNoFallback() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678)
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        let resolved = try #require(target(manager, Self.androidId))
        // 主端点 = 发现；sync 与主端点 ip/port 相同 → 不重复列为回退。
        #expect(resolved.endpoint?.source == "discovery")
        #expect(resolved.fallbackEndpoint == nil)
        #expect(resolved.candidateEndpoints.count == 1)

        // 端口不同则算不同端点，可作为回退。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45679))
        let differentPort = try #require(target(manager, Self.androidId))
        #expect(differentPort.fallbackEndpoint?.source == "sync")
        #expect(differentPort.fallbackEndpoint?.port == 45678)
    }

    @Test
    func syncOnlyTargetExposesNoFallback() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)
        let resolved = try #require(target(manager, Self.androidId))
        #expect(resolved.endpoint?.source == "sync")
        #expect(resolved.fallbackEndpoint == nil)
        #expect(resolved.candidateEndpoints.map(\.ip) == ["192.168.1.10"])
    }

    // MARK: 移除逻辑

    @Test
    func forgetOnlyClearsDiscoveryEndpoint() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        // 同步缓存不会被发现服务的移除清掉。
        manager.noteDeviceEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000)
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId))
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.10", port: 30000))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.10")

        // 发现端点：ip/port 与移除的不一致时不清（防止旧服务移除误删新端点）。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.99", port: 45678))
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45679))
        #expect(target(manager, Self.androidId)?.endpoint?.port == 45678)

        // 匹配时只清 discovery，sync 回退为主端点。
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.10")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint == nil)
        let reloaded = makeManager(fixture)
        #expect(target(reloaded, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(reloaded, Self.androidId)?.endpoint?.ip == "192.168.1.10")

        // 未知设备无参移除不崩溃、不误删。
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.unknownId))
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.10")
    }

    @Test
    func forgetWithoutExpectedEndpointRemovesDiscoveryEndpoint() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.androidId))
        #expect(target(manager, Self.androidId)?.endpoint == nil)
    }

    @Test
    func forgetIsScopedToRemovedDevice() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)

        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.secondAndroidId, ip: "192.168.1.24", port: 45680))

        // 仅移除第二台设备的服务：第一台端点保留。
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.secondAndroidId, ip: "192.168.1.24", port: 45680))
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.23")
        #expect(target(manager, Self.androidId)?.endpoint?.port == 45678)
        #expect(target(manager, Self.secondAndroidId)?.endpoint == nil)
    }

    // MARK: 旧 JSON 兼容

    @Test
    func legacyEndpointsJSONWithoutSourceDecodes() throws {
        // 旧版 luma.transfer.endpoints.v1：没有 source 字段，updatedAt 是 reference date 秒。
        let updatedAt = Date().timeIntervalSinceReferenceDate
        let legacy = """
        {"\(Self.androidId)":{"ip":"192.168.1.9","port":45678,"updatedAt":\(updatedAt)}}
        """
        let legacyData = Data(legacy.utf8)
        let decoded = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyData)
        let endpoint = try #require(decoded[Self.androidId])
        #expect(endpoint.ip == "192.168.1.9")
        #expect(endpoint.port == 45678)
        #expect(endpoint.source == nil)
        #expect(endpoint.isDiscovered == false)
        #expect(abs(endpoint.updatedAt.timeIntervalSinceReferenceDate - updatedAt) < 0.001)

        // 旧存储直接喂给 TransferManager：旧条目无 discovery 来源，迁入 sync 并落盘新 key。
        let fixture = Fixture()
        defer { fixture.dispose() }
        fixture.defaults.set(legacyData, forKey: TransferManager.endpointsStorageKey)
        let manager = makeManager(fixture)
        let migrated = try #require(target(manager, Self.androidId))
        #expect(migrated.endpoint?.ip == "192.168.1.9")
        #expect(migrated.endpoint?.port == 45678)
        #expect(migrated.endpoint?.source == "sync")
        #expect(migrated.endpoint?.isDiscovered == false)
        #expect(migrated.isOnline == true)
        #expect(migrated.fallbackEndpoint == nil)

        // 迁移已写入新 key；旧 key 重写为当前最佳端点。
        let syncRaw = try #require(fixture.defaults.data(forKey: TransferManager.syncEndpointsStorageKey))
        let syncStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: syncRaw)
        #expect(syncStored[Self.androidId]?.source == "sync")
        #expect(syncStored[Self.androidId]?.port == 45678)
        let discoveryRaw = try #require(fixture.defaults.data(forKey: TransferManager.discoveryEndpointsStorageKey))
        let discoveryStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: discoveryRaw)
        #expect(discoveryStored.isEmpty)
        let legacyRaw = try #require(fixture.defaults.data(forKey: TransferManager.endpointsStorageKey))
        let legacyStored = try JSONDecoder().decode([String: TransferDeviceEndpoint].self, from: legacyRaw)
        #expect(legacyStored[Self.androidId]?.source == "sync")
        #expect(legacyStored[Self.androidId]?.port == 45678)

        // 迁入 sync 的端点是回退缓存，不会被「发现移除」删除。
        #expect(!manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.9", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.9")

        // 旧端点被新发现覆盖后：discovery 为主、迁移来的 sync 为回退；发现移除后回退到 sync。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "discovery")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.fallbackEndpoint?.ip == "192.168.1.9")
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.9")

        // 再次启动不会再迁移/覆盖已存在的新 key 状态：重建后仍是 sync 回退端点。
        let reloaded = makeManager(fixture)
        #expect(target(reloaded, Self.androidId)?.endpoint?.source == "sync")
        #expect(target(reloaded, Self.androidId)?.endpoint?.ip == "192.168.1.9")
        #expect(target(reloaded, Self.androidId)?.fallbackEndpoint == nil)
    }

    @Test
    func legacyDiscoverySourcedEntryMigratesToDiscoveryStore() throws {
        // 过渡版本可能把 source=discovery 写进旧 key：迁移到 discovery 存储，仍可被服务移除清掉。
        let fixture = Fixture()
        defer { fixture.dispose() }
        let updatedAt = Date().timeIntervalSinceReferenceDate
        let legacy = """
        {"\(Self.androidId)":{"ip":"192.168.1.23","port":45678,"updatedAt":\(updatedAt),"source":"discovery"}}
        """
        fixture.defaults.set(Data(legacy.utf8), forKey: TransferManager.endpointsStorageKey)
        let manager = makeManager(fixture)
        let migrated = try #require(target(manager, Self.androidId))
        #expect(migrated.endpoint?.source == "discovery")
        #expect(migrated.endpoint?.ip == "192.168.1.23")
        #expect(migrated.fallbackEndpoint == nil)
        #expect(manager.forgetDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint == nil)
    }

    @Test
    func corruptOrUnreadableLegacyJSONDoesNotCrash() throws {
        let fixture = Fixture()
        defer { fixture.dispose() }
        fixture.defaults.set(Data("{not-json".utf8), forKey: TransferManager.endpointsStorageKey)
        // 旧 JSON 解码失败不崩溃，按空端点处理。
        let manager = makeManager(fixture)
        #expect(manager.sendTargets.allSatisfy { $0.endpoint == nil && $0.fallbackEndpoint == nil })

        // 之后正常写入仍可用，并生成合法新 key。
        #expect(manager.noteDiscoveredEndpoint(deviceId: Self.androidId, ip: "192.168.1.23", port: 45678))
        #expect(target(manager, Self.androidId)?.endpoint?.ip == "192.168.1.23")
        let reloaded = makeManager(fixture)
        #expect(target(reloaded, Self.androidId)?.endpoint?.ip == "192.168.1.23")
        #expect(target(reloaded, Self.androidId)?.endpoint?.source == "discovery")
    }

    @Test
    func corruptNewStorageKeyDoesNotCrash() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        fixture.defaults.set(Data("oops".utf8), forKey: TransferManager.syncEndpointsStorageKey)
        fixture.defaults.set(Data("oops".utf8), forKey: TransferManager.discoveryEndpointsStorageKey)
        let manager = makeManager(fixture)
        #expect(manager.sendTargets.allSatisfy { $0.endpoint == nil && $0.fallbackEndpoint == nil })
    }

    @Test
    func endpointJSONRoundTripCarriesOptionalSource() throws {
        let withSource = TransferDeviceEndpoint(
            ip: "192.168.1.23",
            port: 45678,
            updatedAt: Date(timeIntervalSinceReferenceDate: 700_000_000),
            source: "discovery"
        )
        let data = try JSONEncoder().encode(withSource)
        let json = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        #expect(json["source"] as? String == "discovery")
        #expect(json["ip"] as? String == "192.168.1.23")
        #expect(json["port"] as? Int == 45678)
        #expect(try JSONDecoder().decode(TransferDeviceEndpoint.self, from: data) == withSource)

        // source 为 nil 时编码不写该字段，保持与旧格式一致。
        let withoutSource = TransferDeviceEndpoint(
            ip: "192.168.1.9",
            port: 45678,
            updatedAt: Date(timeIntervalSinceReferenceDate: 700_000_000)
        )
        let legacyData = try JSONEncoder().encode(withoutSource)
        let legacyJSON = try #require(try JSONSerialization.jsonObject(with: legacyData) as? [String: Any])
        #expect(legacyJSON["source"] == nil)
        let roundTrip = try JSONDecoder().decode(TransferDeviceEndpoint.self, from: legacyData)
        #expect(roundTrip.source == nil)
        #expect(roundTrip.ip == "192.168.1.9")
    }

    @Test
    func stopDiscoveryWithoutStartIsSafe() {
        let fixture = Fixture()
        defer { fixture.dispose() }
        let manager = makeManager(fixture)
        // 未启动发现时 stop 是幂等空操作（真实 discovery 的启动/停止由 AppDelegate 驱动）。
        manager.stopDiscovery()
        manager.stopDiscovery()
        #expect(manager.sendTargets.allSatisfy { $0.endpoint == nil })
    }
}

/// 测试用注册表：固定返回多台设备，不碰钥匙串。
private final class FixedSyncDeviceRegistry: SyncDeviceRegistry {
    private let stored: [SyncPairedDevice]

    init(devices: [SyncPairedDevice]) {
        stored = devices
    }

    override func devices() -> [SyncPairedDevice] {
        stored
    }
}
