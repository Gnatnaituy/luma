import SwiftUI

/// 启动器里的截图插件页：四个截图动作入口，加上快捷键、屏幕录制权限与输出说明。
/// 这里只负责展示与触发闭包，实际截图流程由主会话接线进来的控制器处理。
struct ScreenshotPluginView: View {
    let shortcutText: String
    let hasPermission: Bool
    let onRegion: () -> Void
    let onWindow: () -> Void
    let onFullScreen: () -> Void
    let onScroll: () -> Void
    let onOpenSettings: () -> Void
    let onRequestPermission: () -> Void

    init(
        shortcutText: String,
        hasPermission: Bool,
        onRegion: @escaping () -> Void,
        onWindow: @escaping () -> Void,
        onFullScreen: @escaping () -> Void,
        onScroll: @escaping () -> Void,
        onOpenSettings: @escaping () -> Void,
        onRequestPermission: @escaping () -> Void
    ) {
        self.shortcutText = shortcutText
        self.hasPermission = hasPermission
        self.onRegion = onRegion
        self.onWindow = onWindow
        self.onFullScreen = onFullScreen
        self.onScroll = onScroll
        self.onOpenSettings = onOpenSettings
        self.onRequestPermission = onRequestPermission
    }

    private var actions: [ScreenshotActionItem] {
        [
            ScreenshotActionItem(
                id: "region",
                symbol: "viewfinder",
                title: L10n.text("区域截图", "Capture Region"),
                subtitle: L10n.text("拖动框选任意区域", "Drag to select any area"),
                tint: .blue,
                action: onRegion
            ),
            ScreenshotActionItem(
                id: "window",
                symbol: "macwindow",
                title: L10n.text("窗口截图", "Capture Window"),
                subtitle: L10n.text("点选一个窗口并截取", "Pick a window to capture"),
                tint: .purple,
                action: onWindow
            ),
            ScreenshotActionItem(
                id: "fullscreen",
                symbol: "display",
                title: L10n.text("截取当前屏幕", "Capture Screen"),
                subtitle: L10n.text("截取当前显示器的完整画面", "Capture the entire current display"),
                tint: .teal,
                action: onFullScreen
            ),
            ScreenshotActionItem(
                id: "scroll",
                symbol: "arrow.up.and.down.square",
                title: L10n.text("滚动截图", "Scroll Capture"),
                subtitle: L10n.text("手动滚动并自动拼接长图", "Scroll manually and stitch a long image"),
                tint: .orange,
                action: onScroll
            )
        ]
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                actionSection
                shortcutSection
                permissionSection
                footerNote
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: - 截图动作

    private var actionSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("camera.viewfinder", L10n.text("截图方式", "Capture"))

            LazyVGrid(
                columns: [
                    GridItem(.adaptive(minimum: 300), spacing: 10, alignment: .top)
                ],
                alignment: .leading,
                spacing: 10
            ) {
                ForEach(actions) { item in
                    ScreenshotActionCard(item: item)
                }
            }
        }
    }

    // MARK: - 快捷键

    private var shortcutSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("keyboard", L10n.text("快捷键", "Shortcut"))

            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("截图快捷键", "Screenshot Shortcut"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Text(shortcutText.isEmpty ? L10n.text("未设置", "Not Set") : shortcutText)
                        .font(.system(size: 13, weight: .semibold, design: .rounded))
                        .padding(.horizontal, 9)
                        .padding(.vertical, 4)
                        .background(
                            LumaTone.controlFill,
                            in: RoundedRectangle(cornerRadius: 6, style: .continuous)
                        )
                        .overlay {
                            LumaRimStroke(cornerRadius: 6)
                        }
                }

                Spacer(minLength: 8)

                Button(L10n.text("修改", "Change"), action: onOpenSettings)
                    .buttonStyle(LumaTextButtonStyle(height: 28))
                    .help(L10n.text("在设置中修改截图快捷键", "Change the screenshot shortcut in Settings"))
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .lumaCard()
        }
    }

    // MARK: - 屏幕录制权限

    private var permissionSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            sectionHeader("lock.shield", L10n.text("屏幕录制权限", "Screen Recording Permission"))

            HStack(alignment: .center, spacing: 12) {
                Image(systemName: hasPermission ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(hasPermission ? Color.green : Color.orange)

                VStack(alignment: .leading, spacing: 3) {
                    Text(hasPermission
                        ? L10n.text("已授权", "Authorized")
                        : L10n.text("未授权", "Not Authorized"))
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(hasPermission ? Color.primary : Color.orange)
                    Text(hasPermission
                        ? L10n.text(
                            "Luma 可以正常截取屏幕内容。",
                            "Luma can capture screen content."
                        )
                        : L10n.text(
                            "需要「屏幕录制」权限才能截图；截图只在本机处理，不会上传。",
                            "Screen Recording permission is required to take screenshots. Screenshots are processed on device and never uploaded."
                        ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Spacer(minLength: 8)

                if !hasPermission {
                    Button(L10n.text("打开系统设置", "Open System Settings"), action: onRequestPermission)
                        .buttonStyle(LumaTextButtonStyle(emphasis: .primary, height: 28))
                        .help(L10n.text(
                            "在系统设置的「屏幕录制」中允许 Luma",
                            "Allow Luma in Screen Recording under System Settings"
                        ))
                }
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .lumaCard(fill: hasPermission ? LumaTone.cardFill : Color.orange.opacity(0.07))
        }
    }

    // MARK: - 输出说明

    private var footerNote: some View {
        Label(
            L10n.text(
                "截图会复制到剪贴板，并自动进入 Luma 的剪贴板历史。",
                "Screenshots are copied to the clipboard and added to Luma's clipboard history."
            ),
            systemImage: "doc.on.clipboard"
        )
        .font(.caption)
        .foregroundStyle(.secondary)
        .fixedSize(horizontal: false, vertical: true)
    }

    private func sectionHeader(_ symbol: String, _ title: String) -> some View {
        Label(title, systemImage: symbol)
            .font(.headline)
    }
}

private struct ScreenshotActionItem: Identifiable {
    let id: String
    let symbol: String
    let title: String
    let subtitle: String
    let tint: Color
    let action: () -> Void
}

private struct ScreenshotActionCard: View {
    let item: ScreenshotActionItem
    @State private var isHovering = false

    var body: some View {
        Button(action: item.action) {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: item.symbol)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(item.tint)
                    .frame(width: 32, height: 32)
                    .background(
                        item.tint.opacity(0.12),
                        in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                    )

                VStack(alignment: .leading, spacing: 3) {
                    Text(item.title)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(.primary)
                    Text(item.subtitle)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .multilineTextAlignment(.leading)
                }

                Spacer(minLength: 0)
            }
            .padding(10)
            .frame(maxWidth: .infinity, minHeight: 64, alignment: .topLeading)
            .background(
                isHovering ? LumaTone.hoverFill : LumaTone.cardFill,
                in: RoundedRectangle(cornerRadius: LumaRadius.card, style: .continuous)
            )
            .overlay {
                LumaRimStroke(cornerRadius: LumaRadius.card)
            }
            .contentShape(RoundedRectangle(cornerRadius: LumaRadius.card, style: .continuous))
        }
        .buttonStyle(.plain)
        .onHover { hovering in
            withAnimation(LumaMotion.quick) {
                isHovering = hovering
            }
        }
        .accessibilityLabel(item.title + L10n.text("，", ", ") + item.subtitle)
    }
}
