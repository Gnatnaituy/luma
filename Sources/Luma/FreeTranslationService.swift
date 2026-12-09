import Foundation

/// 免费 API 翻译的错误，与 `AIServiceError` 保持同一套描述风格。
enum FreeTranslationError: LocalizedError, Equatable {
    case invalidResponse
    case requestFailed(statusCode: Int)
    case emptyResponse

    var errorDescription: String? {
        switch self {
        case .invalidResponse:
            L10n.text("翻译服务返回了无法识别的响应", "The translation service returned an unrecognized response")
        case .requestFailed(let statusCode):
            L10n.text(
                "翻译服务请求失败（HTTP \(statusCode)），请稍后重试或切换其他引擎",
                "Translation request failed (HTTP \(statusCode)). Try again later or switch engines."
            )
        case .emptyResponse:
            L10n.text("翻译服务未返回译文", "The translation service returned no text")
        }
    }
}

/// 免费翻译 API：Google 翻译的公开网页接口（`clients5.google.com`），无需 API Key。
///
/// 该接口没有官方契约，实现按实测行为约束自己：
/// 必须带浏览器 User-Agent，否则返回空译文；文本走 POST 表单，避免 GET 的 URL 长度上限；
/// 超长输入按换行优先切块逐块翻译再拼回。上游限流或变更时错误会原样展示，
/// 用户可随时切回 Apple 系统翻译或 AI 模型翻译。
struct FreeTranslationService {
    /// 与 `AIService` 一致，允许测试注入会话。
    private let session: URLSession

    /// 单次请求的最大字符数。实测约 22 000 字符仍能一次成功，
    /// 取 5 000 留足余量：常见剪贴板文本一次完成，超长文本少量分块。
    static let chunkLimit = 5_000

    /// 该接口的反爬前提：缺浏览器 User-Agent 时只返回空译文。
    private static let userAgent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
        + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    init(session: URLSession = .shared) {
        self.session = session
    }

    /// 把 `text` 翻译为 `targetLanguage`（Google 语言代码，如 `zh-CN`、`en`），
    /// 源语言由接口自动识别。
    func translate(text: String, targetLanguage: String) async throws -> String {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw FreeTranslationError.emptyResponse }
        let chunks = Self.splitChunks(trimmed, limit: Self.chunkLimit)

        var result = ""
        for (index, chunk) in chunks.enumerated() {
            if !chunk.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                result += try await translateChunk(chunk.content, targetLanguage: targetLanguage)
            } else {
                // 整块都是空白（大量连续空行被切块时可能出现）：原样保留，不请求。
                result += chunk.content
            }
            if index < chunks.count - 1 { result += chunk.separator }
        }

        let translation = result.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !translation.isEmpty else { throw FreeTranslationError.emptyResponse }
        return translation
    }

    private func translateChunk(_ text: String, targetLanguage: String) async throws -> String {
        let request = try Self.makeRequest(text: text, targetLanguage: targetLanguage)
        let (data, response) = try await session.data(for: request)
        guard let httpResponse = response as? HTTPURLResponse else {
            throw FreeTranslationError.invalidResponse
        }
        guard (200..<300).contains(httpResponse.statusCode) else {
            throw FreeTranslationError.requestFailed(statusCode: httpResponse.statusCode)
        }
        return try Self.parseResponse(data)
    }

    /// 构造对公开接口的请求：查询串固定，待翻译文本放 POST 表单。
    static func makeRequest(text: String, targetLanguage: String) throws -> URLRequest {
        let endpoint = "https://clients5.google.com/translate_a/t"
            + "?client=dict-chrome-ex&sl=auto&tl=\(targetLanguage)"
        guard let url = URL(string: endpoint) else {
            throw FreeTranslationError.invalidResponse
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 30
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("application/x-www-form-urlencoded; charset=UTF-8", forHTTPHeaderField: "Content-Type")

        // 表单值只保留字母数字，空格、加号、与号等一律转义，
        // 避免 URLComponents 对 “+” 不编码导致服务端把它读成空格。
        let encoded = text.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? text
        request.httpBody = Data("q=\(encoded)".utf8)
        return request
    }

    /// 解析 `[["译文","检测语言"]]` 形态的响应，兼容扁平的 `["译文","检测语言"]`。
    /// 两种形态都把检测到的源语言放在末尾；只有末段长得像语言代码时才剔除。
    static func parseResponse(_ data: Data) throws -> String {
        guard let top = try? JSONSerialization.jsonObject(with: data) as? [Any] else {
            throw FreeTranslationError.invalidResponse
        }
        let segments = (top.first as? [Any] ?? top).compactMap { $0 as? String }
        guard !segments.isEmpty else { throw FreeTranslationError.invalidResponse }

        var translation = segments
        if translation.count > 1, let last = translation.last, Self.isLanguageCode(last) {
            translation.removeLast()
        }
        let joined = translation
            .joined()
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !joined.isEmpty else { throw FreeTranslationError.emptyResponse }
        return joined
    }

    /// 语言代码形如 `en`、`zh-CN`、`zh-TW`。
    private static func isLanguageCode(_ text: String) -> Bool {
        text.range(of: "^[a-zA-Z]{2,3}(-[A-Za-z]{2,8})?$", options: .regularExpression) != nil
    }

    /// 把超长文本切成不超过 `limit` 字符的块：优先在换行处断开，其次退到空格，
    /// 都找不到才硬切。返回每块内容与切块处原来的分隔符，拼回时用它还原排版。
    static func splitChunks(_ text: String, limit: Int) -> [(content: String, separator: String)] {
        guard limit > 0 else { return [(text, "")] }
        var chunks: [(content: String, separator: String)] = []
        var remaining = Substring(text)
        while true {
            if remaining.count <= limit {
                chunks.append((String(remaining), ""))
                return chunks
            }
            let window = remaining.prefix(limit)
            let breakIndex = window.lastIndex(where: { $0.isNewline })
                ?? window.lastIndex(of: " ")
                ?? window.index(before: window.endIndex)
            let content = remaining[remaining.startIndex..<breakIndex]
            let separator = String(remaining[breakIndex])
            chunks.append((String(content), separator))
            remaining = remaining[remaining.index(after: breakIndex)...]
        }
    }
}
