import Foundation
import Testing

@testable import Luma

/// 版本比较、release 解析与检查状态机的单测：全部不联网，网络响应通过 `UpdateChecker` 的
/// `fetcher` 注入。
@Suite
struct UpdateCheckerTests {
    // MARK: - 版本归一化与分段

    @Test
    func normalizedVersionStripsLeadingV() {
        #expect(UpdateChecker.normalizedVersion("v0.2.0") == "0.2.0")
        #expect(UpdateChecker.normalizedVersion("V1.2.3") == "1.2.3")
        #expect(UpdateChecker.normalizedVersion("  v1.2.3  ") == "1.2.3")
        #expect(UpdateChecker.normalizedVersion("1.2.3") == "1.2.3")
        #expect(UpdateChecker.normalizedVersion("") == "")
    }

    @Test
    func versionComponentsHandleMissingAndNonNumericParts() {
        #expect(UpdateChecker.versionComponents("v1.2") == [1, 2])
        #expect(UpdateChecker.versionComponents("1.2.0") == [1, 2, 0])
        #expect(UpdateChecker.versionComponents("1.10.3") == [1, 10, 3])
        // 非数字段与缺失段都按 0 处理，不崩溃也不参与文字比较。
        #expect(UpdateChecker.versionComponents("1.2.x") == [1, 2, 0])
        #expect(UpdateChecker.versionComponents("1.x.3") == [1, 0, 3])
        #expect(UpdateChecker.versionComponents("abc") == [0])
        #expect(UpdateChecker.versionComponents("") == [0])
        #expect(UpdateChecker.versionComponents("   ") == [0])
        #expect(UpdateChecker.versionComponents("v") == [0])
        // 预发布/构建元数据不参与比较。
        #expect(UpdateChecker.versionComponents("1.2.3-beta.1") == [1, 2, 3])
        #expect(UpdateChecker.versionComponents("1.2.3+build.7") == [1, 2, 3])
        #expect(UpdateChecker.versionComponents("1.2.3-rc.1+build.7") == [1, 2, 3])
        // 多出来的段继续比较；每段只取开头数字，后缀文字忽略。
        #expect(UpdateChecker.versionComponents("1.2.3.4") == [1, 2, 3, 4])
        #expect(UpdateChecker.versionComponents("1.2.3rc1") == [1, 2, 3])
    }

    // MARK: - 语义版本比较

    @Test
    func missingComponentsAreTreatedAsZero() {
        #expect(UpdateChecker.compareVersions("1.2", "1.2.0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.2.0", "1.2") == .orderedSame)
        #expect(UpdateChecker.compareVersions("v1.2", "1.2.0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("V1.2.0", "1.2") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.2.0.0", "1.2") == .orderedSame)
        #expect(UpdateChecker.compareVersions("0.1.0", "v0.1") == .orderedSame)
        #expect(!UpdateChecker.isNewerVersion("1.2.0", than: "1.2"))
        #expect(!UpdateChecker.isNewerVersion("v1.2", than: "1.2.0"))
    }

    @Test
    func versionsCompareNumericallyNotLexically() {
        #expect(UpdateChecker.compareVersions("1.10", "1.2") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("1.2", "1.10") == .orderedAscending)
        #expect(UpdateChecker.compareVersions("1.10.0", "1.9.9") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("1.2.10", "1.2.9") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("2.0", "1.99.99") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("1.2.1", "1.2.0") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("1.2.0", "1.2.1") == .orderedAscending)

        #expect(UpdateChecker.isNewerVersion("v1.10.0", than: "1.2.0"))
        #expect(UpdateChecker.isNewerVersion("1.2.1", than: "1.2"))
        #expect(UpdateChecker.isNewerVersion("2.0", than: "1.99.99"))
        #expect(!UpdateChecker.isNewerVersion("1.2.0", than: "1.2"))
        #expect(!UpdateChecker.isNewerVersion("v0.1.0", than: "0.1.0"))
        #expect(!UpdateChecker.isNewerVersion("1.2", than: "1.10"))
    }

    @Test
    func malformedVersionsAreHandledGracefully() {
        #expect(UpdateChecker.compareVersions("", "0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("   ", "0.0.0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("abc", "0.0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("v", "0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.x.3", "1.0.3") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.2.x", "1.2.0") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.2.3", "not-a-version") == .orderedDescending)
        #expect(UpdateChecker.compareVersions("not-a-version", "0.1.0") == .orderedAscending)
        #expect(UpdateChecker.compareVersions("1.2.3-beta.1", "1.2.3") == .orderedSame)
        #expect(UpdateChecker.compareVersions("1.2.3+build.7", "1.2.3") == .orderedSame)
        #expect(!UpdateChecker.isNewerVersion("not-a-version", than: "0.1.0"))
        #expect(!UpdateChecker.isNewerVersion("1.2.x", than: "1.2.0"))
        #expect(UpdateChecker.isNewerVersion("1.2.3", than: "1.2.x"))
    }

    // MARK: - Release 解析

    @Test
    func parseReleaseReadsTagAndHTMLURL() throws {
        let data = Data("""
        {
          "tag_name": "v0.2.0",
          "html_url": "https://github.com/Gnatnaituy/luma/releases/tag/v0.2.0",
          "name": "Luma v0.2.0",
          "draft": false,
          "prerelease": false
        }
        """.utf8)

        let release = try UpdateChecker.parseRelease(from: data)
        #expect(release.tagName == "v0.2.0")
        #expect(release.version == "0.2.0")
        #expect(release.htmlURL.absoluteString == "https://github.com/Gnatnaituy/luma/releases/tag/v0.2.0")
    }

    @Test
    func parseReleaseAcceptsTagsWithoutVPrefixAndTrimsWhitespace() throws {
        let data = Data("""
        {"tag_name":"  V1.10.0  ","html_url":"  https://github.com/Gnatnaituy/luma/releases/tag/1.10.0  "}
        """.utf8)
        let release = try UpdateChecker.parseRelease(from: data)
        #expect(release.tagName == "V1.10.0")
        #expect(release.version == "1.10.0")
        #expect(release.htmlURL.absoluteString == "https://github.com/Gnatnaituy/luma/releases/tag/1.10.0")
    }

    @Test
    func parseReleaseRejectsMalformedPayloads() {
        expectMalformedRelease(Data("not json".utf8))
        expectMalformedRelease(Data("{}".utf8))
        expectMalformedRelease(Data(#"{"tag_name":"v0.2.0"}"#.utf8))
        expectMalformedRelease(Data(#"{"html_url":"https://github.com/Gnatnaituy/luma/releases/tag/v0.2.0"}"#.utf8))
        expectMalformedRelease(Data(#"{"tag_name":"   ","html_url":"https://github.com/Gnatnaituy/luma/releases/tag/v0.2.0"}"#.utf8))
        expectMalformedRelease(Data(#"{"tag_name":"v0.2.0","html_url":"not a url"}"#.utf8))
        expectMalformedRelease(Data(#"{"tag_name":"v0.2.0","html_url":"file:///tmp/release.html"}"#.utf8))
        expectMalformedRelease(Data(#"{"tag_name":"v0.2.0","html_url":"javascript:alert(1)"}"#.utf8))
        expectMalformedRelease(Data())
    }

    // MARK: - 请求与当前版本

    @Test
    func requestTargetsLatestReleaseWithRequiredHeaders() {
        let request = UpdateChecker.makeRequest(currentVersion: "0.1.0")
        #expect(request.url?.absoluteString == "https://api.github.com/repos/Gnatnaituy/luma/releases/latest")
        #expect(UpdateChecker.latestReleaseURL.absoluteString == request.url?.absoluteString)
        #expect(request.httpMethod == "GET")
        #expect(request.value(forHTTPHeaderField: "Accept") == "application/vnd.github+json")
        let userAgent = request.value(forHTTPHeaderField: "User-Agent") ?? ""
        #expect(userAgent.contains("Luma/0.1.0"))
        #expect(userAgent.contains("macOS"))
        #expect(request.timeoutInterval == 15)
    }

    @Test
    func bundleVersionReadsShortVersionStringAndFallsBackToZero() throws {
        // 用两个独立路径：Bundle 会按路径缓存 Info.plist，复用同一路径会读到旧版本。
        let rootURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("luma-update-tests-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: rootURL) }
        let versionedURL = rootURL.appendingPathComponent("Versioned.bundle")
        let unversionedURL = rootURL.appendingPathComponent("Unversioned.bundle")
        try writeInfoPlist(
            ["CFBundleIdentifier": "app.luma.update-tests", "CFBundleShortVersionString": "1.2.3"],
            to: versionedURL
        )
        let versioned = try #require(Bundle(url: versionedURL))
        #expect(UpdateChecker.bundleVersion(in: versioned) == "1.2.3")

        try writeInfoPlist(["CFBundleIdentifier": "app.luma.update-tests"], to: unversionedURL)
        let unversioned = try #require(Bundle(url: unversionedURL))
        #expect(UpdateChecker.bundleVersion(in: unversioned) == "0.0.0")
    }

    // MARK: - 检查状态机（注入 fetcher，不联网）

    @Test
    @MainActor
    func checkReportsUpdateAvailableForNewerRelease() async {
        let releaseURL = URL(string: "https://github.com/Gnatnaituy/luma/releases/tag/v1.10.0")!
        let checker = makeChecker(
            currentVersion: "1.2.0",
            data: releaseData(tag: "v1.10.0", url: releaseURL)
        )

        await checker.check()

        #expect(checker.state == .updateAvailable(version: "1.10.0", url: releaseURL))
        #expect(checker.currentVersion == "1.2.0")
        #expect(checker.availableUpdate?.version == "1.10.0")
        #expect(checker.availableUpdate?.url == releaseURL)
        #expect(!checker.isChecking)
    }

    @Test
    @MainActor
    func checkReportsUpToDateWhenReleaseIsNotNewer() async {
        let releaseURL = URL(string: "https://github.com/Gnatnaituy/luma/releases/tag/v0.1.0")!
        for tag in ["v0.1.0", "0.1.0", "0.0.9", "v0.1", "0.1.0-rc.1"] {
            let checker = makeChecker(
                currentVersion: "0.1.0",
                data: releaseData(tag: tag, url: releaseURL)
            )
            await checker.check()
            #expect(checker.state == .upToDate, "tag \(tag) should not be newer than 0.1.0")
            #expect(checker.availableUpdate == nil)
        }
    }

    @Test
    @MainActor
    func checkPublishesCheckingBeforeResultAndIgnoresDuplicateCalls() async {
        let gate = FetchGate()
        let releaseURL = URL(string: "https://github.com/Gnatnaituy/luma/releases/tag/v0.1.0")!
        let checker = makeChecker(
            currentVersion: "0.1.0",
            data: releaseData(tag: "v0.1.0", url: releaseURL),
            gate: gate
        )

        let first = Task { await checker.check() }
        // 等 check() 进入 checking 状态后再放行响应，不依赖 sleep 时长。
        var sawChecking = false
        for _ in 0..<1_000 {
            if checker.state == .checking {
                sawChecking = true
                break
            }
            await Task.yield()
        }
        #expect(sawChecking)
        #expect(checker.isChecking)

        // 检查进行中重复调用应直接返回，不重复请求也不改写状态。
        await checker.check()
        #expect(checker.state == .checking)

        gate.release()
        await first.value
        #expect(checker.state == .upToDate)
        #expect(!checker.isChecking)
    }

    @Test
    @MainActor
    func checkReportsFailureForHTTPError() async {
        let checker = makeChecker(currentVersion: "0.1.0", data: Data("{}".utf8), statusCode: 500)
        await checker.check()
        guard case .failed(let message) = checker.state else {
            Issue.record("expected failed state, got \(checker.state)")
            return
        }
        #expect(message.contains("500"))
        #expect(!checker.isChecking)
    }

    @Test
    @MainActor
    func checkReportsFailureForMalformedRelease() async {
        let checker = makeChecker(currentVersion: "0.1.0", data: Data("not json".utf8))
        await checker.check()
        guard case .failed(let message) = checker.state else {
            Issue.record("expected failed state, got \(checker.state)")
            return
        }
        #expect(!message.isEmpty)
    }

    @Test
    @MainActor
    func checkReportsFailureForNonHTTPResponse() async {
        let checker = makeChecker(
            currentVersion: "0.1.0",
            data: Data("{}".utf8),
            nonHTTPResponse: true
        )
        await checker.check()
        guard case .failed(let message) = checker.state else {
            Issue.record("expected failed state, got \(checker.state)")
            return
        }
        #expect(!message.isEmpty)
    }

    @Test
    @MainActor
    func checkReportsFailureForTransportError() async {
        let checker = UpdateChecker(currentVersion: "0.1.0") { _ in
            throw URLError(.timedOut)
        }
        await checker.check()
        guard case .failed(let message) = checker.state else {
            Issue.record("expected failed state, got \(checker.state)")
            return
        }
        #expect(!message.isEmpty)
        #expect(!checker.isChecking)
    }

    // MARK: - Helpers

    private func releaseData(tag: String, url: URL) -> Data {
        Data("{\"tag_name\":\"\(tag)\",\"html_url\":\"\(url.absoluteString)\"}".utf8)
    }

    private func makeChecker(
        currentVersion: String,
        data: Data,
        statusCode: Int = 200,
        nonHTTPResponse: Bool = false,
        gate: FetchGate? = nil
    ) -> UpdateChecker {
        UpdateChecker(currentVersion: currentVersion) { _ in
            if let gate {
                await gate.wait()
            }
            let response: URLResponse
            if nonHTTPResponse {
                response = URLResponse(
                    url: UpdateChecker.latestReleaseURL,
                    mimeType: "application/json",
                    expectedContentLength: data.count,
                    textEncodingName: nil
                )
            } else {
                response = HTTPURLResponse(
                    url: UpdateChecker.latestReleaseURL,
                    statusCode: statusCode,
                    httpVersion: "HTTP/1.1",
                    headerFields: ["Content-Type": "application/json"]
                )!
            }
            return (data, response)
        }
    }

    private func expectMalformedRelease(_ data: Data) {
        do {
            let release = try UpdateChecker.parseRelease(from: data)
            Issue.record("expected malformed release to throw, got \(release)")
        } catch let error as UpdateCheckError {
            #expect(error == .malformedRelease)
        } catch {
            Issue.record("unexpected error: \(error)")
        }
    }

    private func writeInfoPlist(_ values: [String: Any], to bundleURL: URL) throws {
        let contentsURL = bundleURL.appendingPathComponent("Contents")
        try FileManager.default.createDirectory(at: contentsURL, withIntermediateDirectories: true)
        let data = try PropertyListSerialization.data(
            fromPropertyList: values,
            format: .xml,
            options: 0
        )
        try data.write(to: contentsURL.appendingPathComponent("Info.plist"))
    }
}

/// 测试用的请求闸门：`wait()` 挂起 fetcher，`release()` 放行，用来稳定观察 `.checking` 状态。
private final class FetchGate: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Void, Never>?
    private var isReleased = false

    func wait() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            lock.lock()
            if isReleased {
                lock.unlock()
                continuation.resume()
            } else {
                self.continuation = continuation
                lock.unlock()
            }
        }
    }

    func release() {
        lock.lock()
        isReleased = true
        let pending = continuation
        continuation = nil
        lock.unlock()
        pending?.resume()
    }
}
