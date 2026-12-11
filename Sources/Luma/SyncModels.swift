import Foundation

// MARK: - 跨平台 JSON 值

/// 同步信封里的 `payload` 需要原样保留未知字段（协议 §4 前向兼容），因此信封不使用
/// 强类型 payload，而是这棵通用 JSON 树。所有分支都是值类型，`Equatable` 逐值比较。
enum SyncJSON: Equatable {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([SyncJSON])
    case object([String: SyncJSON])
}

extension SyncJSON: Codable {
    init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Double.self) {
            self = .number(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if let values = try? container.decode([SyncJSON].self) {
            self = .array(values)
        } else {
            self = .object(try container.decode([String: SyncJSON].self))
        }
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .null: try container.encodeNil()
        case .bool(let value): try container.encode(value)
        case .number(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        case .array(let values): try container.encode(values)
        case .object(let values): try container.encode(values)
        }
    }

    /// 平局裁决用的规范形文本（协议 §6 第 3 条）：紧凑 JSON、对象键按码点排序。
    /// 同一毫秒双写实际不可达，这里只需两端「同样输入同样输出」。
    var canonicalText: String {
        switch self {
        case .null:
            return "null"
        case .bool(let value):
            return value ? "true" : "false"
        case .number(let value):
            if value == value.rounded() && abs(value) < 1e15 {
                return String(format: "%.0f", value)
            }
            return String(value)
        case .string(let value):
            let data = (try? JSONEncoder().encode([value])) ?? Data("".utf8)
            return String(data: data, encoding: .utf8) ?? "\"\""
        case .array(let values):
            return "[" + values.map(\.canonicalText).joined(separator: ",") + "]"
        case .object(let values):
            let entries = values
                .sorted { $0.key < $1.key }
                .map { "\"\($0.key)\":\($0.value.canonicalText)" }
            return "{" + entries.joined(separator: ",") + "}"
        }
    }

    var objectValue: [String: SyncJSON]? {
        if case .object(let value) = self { return value }
        return nil
    }

    var stringValue: String? {
        if case .string(let value) = self { return value }
        return nil
    }

    var numberValue: Double? {
        if case .number(let value) = self { return value }
        return nil
    }
}

// MARK: - 同步记录与信封

/// 一条待同步记录（协议 §4）。`updatedAt` 与 `deletedAt` 均为 epoch 秒、毫秒精度。
/// 字段全部为 `Codable`，编解码由编译器合成。
struct SyncRecord: Codable, Equatable {
    let id: String
    let deviceId: String
    let updatedAt: Double
    let deletedAt: Double?
    let payload: SyncJSON

    var isTombstone: Bool { deletedAt != nil }
}

struct SyncDataset: Codable, Equatable {
    let records: [SyncRecord]
}

struct SyncEnvelope: Codable, Equatable {
    let protocolVersion: Int
    let deviceId: String
    let deviceName: String
    let platform: String
    let appVersion: String
    let syncedAt: Double
    /// Android 端可选携带的传输服务端口（docs/transfer-protocol.md §1）；
    /// Mac 端自身信封恒为 nil，旧 Android 信封无此字段时解码为 nil。
    let transferPort: Int?
    let datasets: [String: SyncDataset]

    enum CodingKeys: String, CodingKey {
        case protocolVersion = "protocol"
        case deviceId, deviceName, platform, appVersion, syncedAt
        case transferPort
        case datasets
    }

    init(
        protocolVersion: Int,
        deviceId: String,
        deviceName: String,
        platform: String,
        appVersion: String,
        syncedAt: Double,
        transferPort: Int? = nil,
        datasets: [String: SyncDataset]
    ) {
        self.protocolVersion = protocolVersion
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.platform = platform
        self.appVersion = appVersion
        self.syncedAt = syncedAt
        self.transferPort = transferPort
        self.datasets = datasets
    }

    /// 合并结果的头部按规范保留 local 原样（协议 §6），因此信封的语义比较只看
    /// datasets；头部字段仅供展示与调试。
    static func == (lhs: SyncEnvelope, rhs: SyncEnvelope) -> Bool {
        lhs.datasets == rhs.datasets
    }
}

// MARK: - 时间

enum SyncTime {
    /// `Date` → epoch 秒（Double，毫秒精度）。
    static func epochSeconds(_ date: Date) -> Double {
        ((date.timeIntervalSince1970 * 1000).rounded()) / 1000
    }

    static func date(fromEpochSeconds value: Double) -> Date {
        Date(timeIntervalSince1970: value)
    }

    /// 墓碑保留期（协议 §6）。
    static let tombstoneRetentionSeconds: Double = 30 * 24 * 3600
}
