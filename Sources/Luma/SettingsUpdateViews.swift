import AppKit
import SwiftUI

/// 设置页的「检查更新」分区。
///
/// 自带检查按钮、状态文案与发布页入口；只依赖共享设计系统（`LumaTextButtonStyle`、
/// `LumaTone`、`L10n`），不引用 `SettingsView.swift` 里的任何符号，因此可以独立插入
/// 设置页的任意位置。
///
/// 两种放置方式：
/// · 默认 `embedded: false`：自带与 `.settingsCard()` 相同的左右 4pt、上下 16pt 留白与
///   底部分隔线，可直接作为一个独立分区插入设置页的 VStack。
/// · `embedded: true`：只保留行内容，适合与已有设置行并列（例如替换原「版本」行，
///   或放在 `applicationContent` 的 VStack 里），由外层的 `settingsCard()` 提供留白。
struct UpdateCheckSection: View {
    @StateObject private var checker: UpdateChecker
    private let embedded: Bool

    /// - Parameters:
    ///   - embedded: 是否去掉外层卡片留白/底部分隔线，作为设置卡片中的一行使用。
    ///   - checker: 可注入的检查器；默认使用应用版本与 GitHub Releases 实时请求。
    init(embedded: Bool = false, checker: UpdateChecker = UpdateChecker()) {
        self.embedded = embedded
        _checker = StateObject(wrappedValue: checker)
    }

    var body: some View {
        content
            .padding(.horizontal, embedded ? 0 : 4)
            .padding(.vertical, embedded ? 0 : 16)
            .overlay(alignment: .bottom) {
                if !embedded {
                    Divider()
                }
            }
    }

    private var content: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 14) {
                Image(systemName: "arrow.triangle.2.circlepath")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("检查更新", "Check for Updates"))
                        .font(.headline)
                    Text(currentVersionDescription)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                Button {
                    Task { await checker.check() }
                } label: {
                    if checker.state == .checking {
                        HStack(spacing: 6) {
                            ProgressView()
                                .controlSize(.small)
                            Text(L10n.text("检查中…", "Checking…"))
                        }
                    } else {
                        Text(L10n.text("检查更新", "Check for Updates"))
                    }
                }
                .buttonStyle(LumaTextButtonStyle())
                .disabled(checker.state == .checking)
                .help(L10n.text("从 GitHub Releases 检查最新版本", "Check the latest release on GitHub"))
                .accessibilityLabel(L10n.text("检查更新", "Check for Updates"))
            }

            statusContent
        }
    }

    private var currentVersionDescription: String {
        L10n.text(
            "当前版本 \(Self.displayVersion(checker.currentVersion))",
            "Current version \(Self.displayVersion(checker.currentVersion))"
        )
    }

    @ViewBuilder
    private var statusContent: some View {
        switch checker.state {
        case .idle:
            Label(
                L10n.text(
                    "从 GitHub Releases 手动检查最新版本，不会在后台自动检查。",
                    "Manually checks GitHub Releases for the latest version. Nothing runs in the background."
                ),
                systemImage: "info.circle"
            )
            .font(.caption)
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
        case .checking:
            HStack(spacing: 8) {
                ProgressView()
                    .controlSize(.small)
                Text(L10n.text("正在检查更新…", "Checking for updates…"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        case .upToDate:
            Label(
                L10n.text("已是最新版本。", "You're on the latest version."),
                systemImage: "checkmark.circle.fill"
            )
            .font(.caption)
            .foregroundStyle(.green)
        case .updateAvailable(let version, let url):
            HStack(alignment: .center, spacing: 10) {
                Label(
                    L10n.text(
                        "发现新版本 \(Self.displayVersion(version))。",
                        "Version \(Self.displayVersion(version)) is available."
                    ),
                    systemImage: "arrow.down.circle.fill"
                )
                .font(.caption.weight(.medium))
                .foregroundStyle(Color.accentColor)
                .fixedSize(horizontal: false, vertical: true)

                Spacer(minLength: 12)

                Button(L10n.text("查看发布页", "View Release")) {
                    checker.openReleaseURL(url)
                }
                .buttonStyle(LumaTextButtonStyle(height: 28))
                .help(L10n.text("在浏览器中打开发布页", "Open the release page in your browser"))
            }
        case .failed(let message):
            Label(message, systemImage: "exclamationmark.triangle.fill")
                .font(.caption)
                .foregroundStyle(.red)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
        }
    }

    /// 展示用版本号：统一带小写 `v` 前缀；非数字开头的 tag（如 `release-1.0`）原样展示。
    private static func displayVersion(_ version: String) -> String {
        let trimmed = version.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.hasPrefix("v") || trimmed.hasPrefix("V") {
            return "v" + trimmed.dropFirst()
        }
        if let first = trimmed.first, first.isNumber {
            return "v\(trimmed)"
        }
        return trimmed
    }
}
