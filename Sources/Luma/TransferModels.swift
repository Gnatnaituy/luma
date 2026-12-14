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
