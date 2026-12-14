import AppKit
import Combine
import Foundation

/// 一次更新检查的结果状态。
enum UpdateCheckState: Equatable, Sendable {
    /// 尚未检查。
    case idle
    /// 正在请求 GitHub Releases。
    case checking
    /// 当前已是最新版本（远端版本不高于本机版本）。
    case upToDate
    /// 有可用更新。`version` 已去掉 tag 的 `v`/`V` 前缀，`url` 为发布页地址。
    case updateAvailable(version: String, url: URL)
    /// 检查失败，附带可直接展示给用户的说明。
    case failed(message: String)
}

/// GitHub Releases API 返回的最新发布信息（只保留更新检查需要的字段）。
struct UpdateRelease: Equatable, Sendable {
    /// 原始 `tag_name`，例如 `v0.2.0`。
    let tagName: String
    /// `html_url`，发布页地址。
    let htmlURL: URL

    /// 归一化后的版本号（去掉前导 `v`/`V`），用于比较和展示。
    var version: String { UpdateChecker.normalizedVersion(tagName) }
}

/// 更新检查可能抛出的错误。
enum UpdateCheckError: LocalizedError, Equatable {
    /// 响应不是 HTTP 响应。
    case invalidResponse
    /// 服务器返回了非 2xx 状态码。
    case httpStatus(Int)
    /// 响应体不是预期的 release JSON（缺少字段、tag 为空或链接非法）。
    case malformedRelease

    var errorDescription: String? {
        switch self {
        case .invalidResponse:
            L10n.text("服务器返回了无法识别的响应。", "The server returned an unrecognized response.")
        case .httpStatus(let code):
            switch code {
            case 404:
                L10n.text("还没有可用的发布版本。", "No release has been published yet.")
            case 403, 429:
                L10n.text("请求过于频繁，请稍后再试。", "Too many requests. Please try again later.")
            default:
                L10n.text("检查更新失败（HTTP \(code)）。", "Update check failed (HTTP \(code)).")
            }
        case .malformedRelease:
            L10n.text("发布信息格式不正确。", "The release information is malformed.")
        }
    }
}

/// 手动检查 GitHub Releases 是否有新版本。
///
/// 只做一件事：GET 最新 release，解析 `tag_name` / `html_url`，与当前 App 的
/// `CFBundleShortVersionString` 做语义版本比较。网络请求通过 `fetcher` 注入，
/// 单元测试可以完全不联网地驱动整个状态机。
///
/// `check()` 在主线程更新 `state`；版本比较与 release 解析都是不依赖网络、
/// Bundle 或 UI 的纯函数。
final class UpdateChecker: ObservableObject {
    /// GitHub Releases API 的最新发布地址。
    static let latestReleaseURL = URL(string: "https://api.github.com/repos/Gnatnaituy/luma/releases/latest")!

    /// 网络请求实现，返回类型与 `URLSession.data(for:)` 对齐，便于注入测试替身。
    typealias Fetcher = @Sendable (URLRequest) async throws -> (Data, URLResponse)

    /// 检查结果；UI 直接观察它。
    @Published private(set) var state: UpdateCheckState = .idle

    /// 当前 App 版本，取自 `Bundle.main` 的 `CFBundleShortVersionString`；缺失时为 `0.0.0`。
    let currentVersion: String

    private let fetcher: Fetcher

    /// - Parameters:
    ///   - currentVersion: 当前版本；默认读取 `Bundle.main` 的 `CFBundleShortVersionString`。
    ///   - fetcher: 网络请求实现；默认使用 `URLSession.shared`，测试可注入内存响应。
    init(
        currentVersion: String = UpdateChecker.bundleVersion(in: .main),
        fetcher: @escaping Fetcher = { request in
            try await UpdateChecker.liveFetcher(request)
        }
    ) {
        self.currentVersion = currentVersion
        self.fetcher = fetcher
    }

    /// 当前是否正在检查。
    var isChecking: Bool { state == .checking }

    /// 有可用更新时返回版本与发布页地址，否则为 `nil`。
    var availableUpdate: (version: String, url: URL)? {
        guard case .updateAvailable(let version, let url) = state else { return nil }
        return (version, url)
    }

    /// 手动检查一次更新。检查进行中时重复调用会被忽略。
    @MainActor
    func check() async {
        guard state != .checking else { return }
        state = .checking

        do {
            let (data, response) = try await fetcher(Self.makeRequest(currentVersion: currentVersion))
            guard let http = response as? HTTPURLResponse else {
                throw UpdateCheckError.invalidResponse
            }
            guard (200..<300).contains(http.statusCode) else {
                throw UpdateCheckError.httpStatus(http.statusCode)
            }
            let release = try Self.parseRelease(from: data)
            if Self.isNewerVersion(release.version, than: currentVersion) {
                state = .updateAvailable(version: release.version, url: release.htmlURL)
            } else {
                state = .upToDate
            }
        } catch is CancellationError {
            // 取消不是失败：回到未检查状态，用户还可以再点一次。
            state = .idle
        } catch {
            state = .failed(message: Self.failureMessage(for: error))
        }
    }

    /// 用默认浏览器打开发布页。
    @MainActor
    @discardableResult
    func openReleaseURL(_ url: URL) -> Bool {
        NSWorkspace.shared.open(url)
    }

    // MARK: - 请求

    /// 构造 GitHub Releases API 请求：固定 Accept / User-Agent 头，15 秒超时。
    static func makeRequest(currentVersion: String) -> URLRequest {
        var request = URLRequest(url: latestReleaseURL)
        request.httpMethod = "GET"
        request.timeoutInterval = 15
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("Luma/\(currentVersion) (macOS)", forHTTPHeaderField: "User-Agent")
        request.setValue("2022-11-28", forHTTPHeaderField: "X-GitHub-Api-Version")
        return request
    }

    /// 默认网络实现；单独抽出来，让 `Fetcher` 的默认参数保持可读且 Sendable。
    static func liveFetcher(_ request: URLRequest) async throws -> (Data, URLResponse) {
        try await URLSession.shared.data(for: request)
    }

    // MARK: - 解析

    /// 解析 GitHub Releases API 的响应体；只有 `tag_name` 与 http(s) 的 `html_url` 是必需的，
    /// 其余字段（name、body、assets 等）直接忽略。
    static func parseRelease(from data: Data) throws -> UpdateRelease {
        let payload: ReleasePayload
        do {
            payload = try JSONDecoder().decode(ReleasePayload.self, from: data)
        } catch {
            throw UpdateCheckError.malformedRelease
        }

        let tagName = payload.tagName.trimmingCharacters(in: .whitespacesAndNewlines)
        let urlString = payload.htmlURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !tagName.isEmpty,
              let url = URL(string: urlString),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            throw UpdateCheckError.malformedRelease
        }
        return UpdateRelease(tagName: tagName, htmlURL: url)
    }

    // MARK: - 当前版本

    /// 读取指定 Bundle 的 `CFBundleShortVersionString`；缺失或为空时回退到 `0.0.0`。
    static func bundleVersion(in bundle: Bundle) -> String {
        let raw = (bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? ""
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "0.0.0" : trimmed
    }

    // MARK: - 版本比较（纯函数）

    /// 去掉首尾空白与前导 `v`/`V`，供比较与展示使用。
    static func normalizedVersion(_ raw: String) -> String {
        var value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if value.hasPrefix("v") || value.hasPrefix("V") {
            value.removeFirst()
        }
        return value.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 把版本号拆成数字分量。
    ///
    /// 规则：去掉 `v`/`V` 前缀；`-`/`+` 之后视为预发布/构建元数据，不参与比较；
    /// 按 `.` 分段，每段只取开头的 ASCII 数字，缺失或非数字段按 0 处理。
    /// 因此 `1.2`、`1.2.0`、`v1.2` 得到等价的数值序列，`1.2.x` 等价于 `1.2.0`，
    /// 任何格式错误的字符串都会被安全地归零而不会崩溃。
    static func versionComponents(_ raw: String) -> [Int] {
        let normalized = normalizedVersion(raw)
        let core = normalized.split(whereSeparator: { $0 == "-" || $0 == "+" }).first.map(String.init) ?? ""
        let pieces = core.split(separator: ".", omittingEmptySubsequences: false)
        guard !pieces.isEmpty else { return [0] }
        return pieces.map { piece in
            let digits = piece.prefix { $0.isASCII && $0.isNumber }
            return Int(digits) ?? 0
        }
    }

    /// 语义版本比较：按数值逐段比较，缺失段按 0 补齐。
    /// 例：`1.10 > 1.2`、`1.2 == 1.2.0`、`v1.2.0 == 1.2.0`。
    static func compareVersions(_ lhs: String, _ rhs: String) -> ComparisonResult {
        let left = versionComponents(lhs)
        let right = versionComponents(rhs)
        let count = max(left.count, right.count)
        for index in 0..<count {
            let leftValue = index < left.count ? left[index] : 0
            let rightValue = index < right.count ? right[index] : 0
            if leftValue != rightValue {
                return leftValue < rightValue ? .orderedAscending : .orderedDescending
            }
        }
        return .orderedSame
    }

    /// `candidate` 是否比 `current` 新。
    static func isNewerVersion(_ candidate: String, than current: String) -> Bool {
        compareVersions(candidate, current) == .orderedDescending
    }

    // MARK: - 错误展示

    /// 把网络/解析错误转成可直接显示给用户的中文/英文说明。
    static func failureMessage(for error: Error) -> String {
        if let checkError = error as? UpdateCheckError {
            return checkError.errorDescription ?? L10n.text("检查更新失败。", "Update check failed.")
        }
        if let urlError = error as? URLError {
            switch urlError.code {
            case .notConnectedToInternet, .networkConnectionLost:
                return L10n.text(
                    "当前没有网络连接，请检查网络后重试。",
                    "No internet connection. Check your network and try again."
                )
            case .timedOut:
                return L10n.text("请求超时，请稍后重试。", "The request timed out. Please try again later.")
            case .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed:
                return L10n.text(
                    "无法连接 GitHub，请检查网络后重试。",
                    "Could not reach GitHub. Check your network and try again."
                )
            default:
                break
            }
        }
        let detail = error.localizedDescription.trimmingCharacters(in: .whitespacesAndNewlines)
        return detail.isEmpty
            ? L10n.text("检查更新失败。", "Update check failed.")
            : L10n.text("检查更新失败：\(detail)", "Update check failed: \(detail)")
    }
}

/// GitHub Releases API 响应中与更新检查相关的字段。
private struct ReleasePayload: Decodable {
    let tagName: String
    let htmlURL: String

    enum CodingKeys: String, CodingKey {
        case tagName = "tag_name"
        case htmlURL = "html_url"
    }
}
