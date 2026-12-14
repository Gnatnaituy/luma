import AppKit
import Foundation
import UniformTypeIdentifiers
import Vision

// MARK: - otpauth 链接

struct TwoFactorAccountDraft: Equatable {
    var issuer: String
    var name: String
    var secret: String
    var algorithm: TOTPAlgorithm = .sha1
    var digits: Int = 6
    var period: Int = 30

    var normalizedSecret: String { Base32.normalized(secret) }

    /// 与 `TwoFactorAccount` 一致的展示文案，用于导入结果与表单预览。
    var displayTitle: String { issuer.isEmpty ? name : issuer }

    var displaySubtitle: String {
        name == displayTitle ? detailText : "\(name) · \(detailText)"
    }

    var detailText: String {
        L10n.text(
            "\(algorithm.title) · \(digits) 位 · \(period) 秒",
            "\(algorithm.title) · \(digits) digits · \(period)s"
        )
    }

    /// 手动输入与链接导入共用的校验：密钥可解码、参数在允许范围内、标题非空。
    func validated() -> Result<TwoFactorAccountDraft, OTPAuthImportError> {
        let trimmedIssuer = issuer.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !(trimmedIssuer.isEmpty && trimmedName.isEmpty) else { return .failure(.missingLabel) }
        guard let secretData = Base32.decode(secret) else { return .failure(.invalidSecret) }
        guard secretData.count >= TOTPGenerator.minimumSecretBytes else { return .failure(.secretTooShort) }
        guard TOTPGenerator.allowedDigits.contains(digits) else { return .failure(.invalidDigits) }
        guard TOTPGenerator.allowedPeriods.contains(period) else { return .failure(.invalidPeriod) }

        var draft = self
        draft.issuer = trimmedIssuer
        draft.name = trimmedName.isEmpty ? trimmedIssuer : trimmedName
        draft.secret = Base32.normalized(secret)
        return .success(draft)
    }
}

enum OTPAuthImportError: Error, Equatable, LocalizedError {
    case missingLink
    case migrationNotSupported
    case counterBasedNotSupported
    case missingSecret
    case invalidSecret
    case secretTooShort
    case invalidDigits
    case invalidPeriod
    case missingLabel

    var errorDescription: String? {
        switch self {
        case .missingLink:
            L10n.text("没有识别到 otpauth:// 链接", "No otpauth:// link was found")
        case .migrationNotSupported:
            L10n.text(
                "这是 Google Authenticator 迁移二维码，暂不支持，请在原应用中逐个查看密钥",
                "This is a Google Authenticator migration code, which is not supported yet. Read each secret in the original app instead"
            )
        case .counterBasedNotSupported:
            L10n.text("暂不支持基于计数器的 HOTP 账户", "Counter-based HOTP accounts are not supported yet")
        case .missingSecret:
            L10n.text("链接缺少 secret 参数", "The link has no secret parameter")
        case .invalidSecret:
            L10n.text("密钥不是合法的 Base32 字符串", "The secret is not valid Base32")
        case .secretTooShort:
            L10n.text("密钥太短，请检查是否复制完整", "The secret is too short. Check that it was copied completely")
        case .invalidDigits:
            L10n.text("验证码位数需要在 4 到 10 之间", "Code length must be between 4 and 10 digits")
        case .invalidPeriod:
            L10n.text("刷新周期需要在 1 到 600 秒之间", "The refresh period must be between 1 and 600 seconds")
        case .missingLabel:
            L10n.text("请填写发行方或账户名", "Enter an issuer or account name")
        }
    }
}

enum OTPAuthURIParser {
    static let scheme = "otpauth://"
    static let migrationScheme = "otpauth-migration://"

    /// 从任意文本（粘贴内容、二维码载荷或导出文件）中取出第一条 otpauth 链接。
    static func firstLink(in text: String) -> String? {
        links(in: text).first
    }

    /// 取出文本里的全部 otpauth 链接。
    ///
    /// Ente Auth 的明文导出是每行一条 `otpauth://` 链接，Aegis、2FAS 等导出里也常把链接
    /// 作为字段值，所以按「以空白分隔的 token」逐个扫描，比按行切分更宽容。
    static func links(in text: String) -> [String] {
        var links: [String] = []
        var remainder = Substring(text)
        while let range = remainder.range(of: "otpauth", options: [.caseInsensitive]) {
            let candidate = remainder[range.lowerBound...]
            let end = candidate.firstIndex(where: \.isWhitespace) ?? candidate.endIndex
            let token = String(candidate[candidate.startIndex..<end])
            let lowercased = token.lowercased()
            if lowercased.hasPrefix(scheme) || lowercased.hasPrefix(migrationScheme) {
                links.append(token)
            }
            remainder = candidate[end...]
        }
        return links
    }

    static func draft(from raw: String) -> Result<TwoFactorAccountDraft, OTPAuthImportError> {
        guard let link = firstLink(in: raw) else { return .failure(.missingLink) }
        let lowercased = link.lowercased()
        guard !lowercased.hasPrefix(migrationScheme) else { return .failure(.migrationNotSupported) }
        guard lowercased.hasPrefix(scheme) else { return .failure(.missingLink) }

        let body = String(link.dropFirst(scheme.count))
        let segments = body.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let labelPath = String(segments[0])
        let query = segments.count > 1 ? String(segments[1]) : ""

        let pathParts = labelPath.split(separator: "/", maxSplits: 1, omittingEmptySubsequences: false)
        let type = pathParts.first?.lowercased() ?? ""
        guard type == "totp" || type == "hotp" else { return .failure(.missingLink) }
        guard type == "totp" else { return .failure(.counterBasedNotSupported) }

        let label = decodeComponent(pathParts.count > 1 ? String(pathParts[1]) : "")
        let parameters = self.parameters(in: query)

        guard let rawSecret = parameters["secret"], !rawSecret.isEmpty else {
            return .failure(.missingSecret)
        }

        var digits = 6
        if let rawDigits = parameters["digits"], !rawDigits.isEmpty {
            guard let value = Int(rawDigits) else { return .failure(.invalidDigits) }
            digits = value
        }

        var period = 30
        if let rawPeriod = parameters["period"], !rawPeriod.isEmpty {
            guard let value = Int(rawPeriod) else { return .failure(.invalidPeriod) }
            period = value
        }

        let labelIssuer: String
        let labelName: String
        if let colon = label.firstIndex(of: ":") {
            labelIssuer = String(label[label.startIndex..<colon]).trimmingCharacters(in: .whitespaces)
            labelName = String(label[label.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
        } else {
            labelIssuer = ""
            labelName = label.trimmingCharacters(in: .whitespaces)
        }

        let queryIssuer = parameters["issuer"]?.trimmingCharacters(in: .whitespaces) ?? ""
        let draft = TwoFactorAccountDraft(
            issuer: queryIssuer.isEmpty ? labelIssuer : queryIssuer,
            name: labelName,
            secret: rawSecret,
            algorithm: TOTPAlgorithm.named(parameters["algorithm"]),
            digits: digits,
            period: period
        )
        return draft.validated()
    }

    static func parameters(in query: String) -> [String: String] {
        var parameters: [String: String] = [:]
        for pair in query.split(separator: "&", omittingEmptySubsequences: true) {
            let pieces = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard let rawKey = pieces.first else { continue }
            let key = decodeComponent(String(rawKey)).lowercased()
            let value = pieces.count > 1 ? decodeComponent(String(pieces[1])) : ""
            if parameters[key] == nil { parameters[key] = value }
        }
        return parameters
    }

    static func decodeComponent(_ text: String) -> String {
        text.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? text
    }
}

// MARK: - 二维码识别

enum TwoFactorQRCodeDecoder {
    /// 识别图片中的条码载荷（去重、保持顺序）。截图、图片文件与剪贴板图片都走这里。
    static func payloads(in image: NSImage) -> [String] {
        guard let cgImage = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
            return []
        }
        return payloads(in: cgImage)
    }

    static func payloads(in data: Data) -> [String] {
        guard let image = NSImage(data: data) else { return [] }
        return payloads(in: image)
    }

    static func payloads(in url: URL) -> [String] {
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return [] }
        return payloads(in: data)
    }

    static func payloads(in cgImage: CGImage) -> [String] {
        let request = VNDetectBarcodesRequest()
        let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
        do {
            try handler.perform([request])
        } catch {
            return []
        }

        var seen = Set<String>()
        var payloads: [String] = []
        for observation in request.results ?? [] {
            guard let payload = observation.payloadStringValue?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !payload.isEmpty,
                  seen.insert(payload).inserted else { continue }
            payloads.append(payload)
        }
        return payloads
    }
}

/// 截图场景下读取剪贴板里的图片：位图、NSImage 对象与图片文件都接受。
enum TwoFactorClipboardImage {
    static func read(from pasteboard: NSPasteboard = .general) -> NSImage? {
        for type in [NSPasteboard.PasteboardType.png, .tiff] {
            if let data = pasteboard.data(forType: type), let image = NSImage(data: data) {
                return image
            }
        }
        if let images = pasteboard.readObjects(forClasses: [NSImage.self]) as? [NSImage],
           let image = images.first {
            return image
        }
        if let urls = pasteboard.readObjects(
            forClasses: [NSURL.self],
            options: [.urlReadingFileURLsOnly: true]
        ) as? [URL] {
            for url in urls where isImageFile(url) {
                if let image = NSImage(contentsOf: url) { return image }
            }
        }
        return nil
    }

    static func isImageFile(_ url: URL) -> Bool {
        guard let type = UTType(filenameExtension: url.pathExtension) else { return false }
        return type.conforms(to: .image)
    }
}

// MARK: - 导入

struct TwoFactorImport: Equatable {
    enum Source: Equatable {
        case clipboard
        case file(String)
    }

    struct Item: Equatable, Identifiable {
        let payload: String
        let result: Result<TwoFactorAccountDraft, OTPAuthImportError>

        var id: String { payload }
        var draft: TwoFactorAccountDraft? {
            if case .success(let value) = result { return value }
            return nil
        }
        var error: OTPAuthImportError? {
            if case .failure(let error) = result { return error }
            return nil
        }
    }

    let source: Source
    let items: [Item]

    var drafts: [TwoFactorAccountDraft] { items.compactMap(\.draft) }
    var isEmpty: Bool { items.isEmpty }

    var sourceTitle: String {
        switch source {
        case .clipboard: L10n.text("剪贴板图片", "Clipboard image")
        case .file(let name): name
        }
    }
}

enum TwoFactorImporter {
    static func importFromClipboardImage(_ image: NSImage) -> TwoFactorImport {
        make(payloads: TwoFactorQRCodeDecoder.payloads(in: image), source: .clipboard)
    }

    static func importFromClipboard() -> TwoFactorImport? {
        guard let image = TwoFactorClipboardImage.read() else { return nil }
        return importFromClipboardImage(image)
    }

    static func importFromFile(_ url: URL) -> TwoFactorImport {
        make(
            payloads: TwoFactorQRCodeDecoder.payloads(in: url),
            source: .file(url.lastPathComponent)
        )
    }

    static func importFromText(_ text: String) -> TwoFactorImport? {
        guard let link = OTPAuthURIParser.firstLink(in: text) else { return nil }
        return make(payloads: [link], source: .clipboard)
    }

    /// 读取导出文件（Ente Auth 明文导出、逐行 otpauth 链接、含链接的 JSON 等）。
    static func importFromExportFile(_ url: URL) -> TwoFactorImport? {
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return nil }
        let text = String(data: data, encoding: .utf8)
            ?? String(data: data, encoding: .isoLatin1)
        guard let text else { return nil }
        return importFromExportText(text, fileName: url.lastPathComponent)
    }

    static func importFromExportText(_ text: String, fileName: String) -> TwoFactorImport {
        make(payloads: OTPAuthURIParser.links(in: text), source: .file(fileName))
    }

    static func make(payloads: [String], source: TwoFactorImport.Source) -> TwoFactorImport {
        TwoFactorImport(
            source: source,
            items: payloads.map { TwoFactorImport.Item(payload: $0, result: OTPAuthURIParser.draft(from: $0)) }
        )
    }
}
