import CryptoKit
import Foundation

// MARK: - 算法

enum TOTPAlgorithm: String, CaseIterable, Codable, Identifiable {
    case sha1
    case sha256
    case sha512

    var id: String { rawValue }
    var title: String { rawValue.uppercased() }

    /// otpauth 链接里的算法名。未知取值按规范默认 SHA-1 处理（`SHA-1`、`sha_1` 同样识别）。
    static func named(_ raw: String?) -> TOTPAlgorithm {
        guard let raw else { return .sha1 }
        let normalized = raw
            .lowercased()
            .replacingOccurrences(of: "-", with: "")
            .replacingOccurrences(of: "_", with: "")
        return TOTPAlgorithm(rawValue: normalized) ?? .sha1
    }
}

// MARK: - Base32

enum Base32 {
    private static let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")

    /// 归一化密钥：大写并去掉空格、连字符与填充，便于比较与保存。
    static func normalized(_ text: String) -> String {
        text.uppercased().filter { character in
            !character.isWhitespace && character != "-" && character != "="
        }
    }

    /// 解码 Base32（RFC 4648，容忍小写、空格、连字符与填充）。
    static func decode(_ text: String) -> Data? {
        var buffer = 0
        var bits = 0
        var output = Data()
        for character in normalized(text) {
            guard let value = alphabet.firstIndex(of: character) else { return nil }
            buffer = (buffer << 5) | value
            bits += 5
            if bits >= 8 {
                bits -= 8
                output.append(UInt8((buffer >> bits) & 0xFF))
                buffer &= (1 << bits) - 1
            }
        }
        return output.isEmpty ? nil : output
    }
}

// MARK: - 验证码生成

enum TOTPGenerator {
    /// 密钥长度下限（80 位）：再短的密钥几乎都是输入错误。
    static let minimumSecretBytes = 10
    static let allowedDigits = 4...10
    static let allowedPeriods = 1...600

    static func counter(at date: Date, period: Int) -> UInt64 {
        let interval = max(0, date.timeIntervalSince1970)
        return UInt64(interval / Double(max(1, period)))
    }

    /// RFC 4226 的 HMAC 截断。
    static func hotp(
        secret: Data,
        counter: UInt64,
        algorithm: TOTPAlgorithm,
        digits: Int
    ) -> String {
        let message = withUnsafeBytes(of: counter.bigEndian) { Data($0) }
        let key = SymmetricKey(data: secret)
        let digest: Data
        switch algorithm {
        case .sha1: digest = Data(HMAC<Insecure.SHA1>.authenticationCode(for: message, using: key))
        case .sha256: digest = Data(HMAC<SHA256>.authenticationCode(for: message, using: key))
        case .sha512: digest = Data(HMAC<SHA512>.authenticationCode(for: message, using: key))
        }

        let bytes = [UInt8](digest)
        let offset = Int(bytes[bytes.count - 1] & 0x0F)
        let truncated = (UInt32(bytes[offset] & 0x7F) << 24)
            | (UInt32(bytes[offset + 1]) << 16)
            | (UInt32(bytes[offset + 2]) << 8)
            | UInt32(bytes[offset + 3])

        let count = min(max(digits, allowedDigits.lowerBound), allowedDigits.upperBound)
        var modulus: UInt32 = 1
        for _ in 0..<count { modulus *= 10 }
        return String(format: "%0\(count)d", truncated % modulus)
    }

    /// RFC 6238 的 TOTP。
    static func code(
        secret: Data,
        algorithm: TOTPAlgorithm,
        digits: Int,
        period: Int,
        at date: Date
    ) -> String {
        hotp(
            secret: secret,
            counter: counter(at: date, period: period),
            algorithm: algorithm,
            digits: digits
        )
    }

    static func remainingSeconds(period: Int, at date: Date) -> Int {
        let length = max(1, period)
        let elapsed = Int(max(0, date.timeIntervalSince1970))
        return length - (elapsed % length)
    }

    /// 当前周期已经走完的比例，用于倒计时环。
    static func progress(period: Int, at date: Date) -> Double {
        let length = max(1, period)
        return Double(length - remainingSeconds(period: period, at: date)) / Double(length)
    }

    /// 六位验证码按 `123 456` 分组，八位按 `1234 5678` 分组，便于核对。
    static func grouped(_ code: String) -> String {
        guard code.count > 4 else { return code }
        let middle = code.index(code.startIndex, offsetBy: code.count / 2)
        return "\(code[code.startIndex..<middle]) \(code[middle...])"
    }

    /// 隐藏状态下的占位符：保留分组空格，宽度与真实验证码一致，切换时不跳动。
    static func masked(_ code: String) -> String {
        String(grouped(code).map { $0.isNumber ? "•" : $0 })
    }

    /// 按当前显示模式输出验证码。
    static func display(_ code: String, hidden: Bool) -> String {
        hidden ? masked(code) : grouped(code)
    }
}

