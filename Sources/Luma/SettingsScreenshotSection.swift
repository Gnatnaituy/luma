import SwiftUI

extension SettingsView {
    var screenshotContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("截图快捷键", "Screenshot Shortcut"))
                        .font(.headline)
                    Text(L10n.text(
                        "按下快捷键后进入区域框选；至少需要包含 ⌘、⌥ 或 ⌃。",
                        "Press the shortcut to start region selection; it must include ⌘, ⌥, or ⌃."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                ShortcutRecorder(
                    shortcut: screenshotSettings.shortcut,
                    onChange: { screenshotSettings.bind($0) }
                )
                .frame(width: 190, height: 34)
            }

            if let error = screenshotSettings.shortcutError {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.red)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("完成后默认动作", "Default Completion Action"))
                        .font(.headline)
                    Text(L10n.text(
                        "按 Enter 时执行：复制到剪贴板或打开保存面板；⌘C / ⌘S 始终可用。",
                        "What Enter does: copy to the clipboard or open the save panel; ⌘C and ⌘S always work."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { screenshotSettings.completionAction },
                        set: { screenshotSettings.setCompletionAction($0) }
                    ),
                    values: ScreenshotCompletionAction.allCases,
                    title: { $0.title }
                )
                .frame(width: 190)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("保存默认位置", "Default Save Location"))
                        .font(.headline)
                    Text(L10n.text(
                        "保存面板默认打开的文件夹；也可以跟随上次保存位置。",
                        "The folder the save panel opens in; optionally follow the last used folder."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { screenshotSettings.saveDirectory },
                        set: { screenshotSettings.setSaveDirectory($0) }
                    ),
                    values: ScreenshotSaveDirectory.allCases,
                    title: { $0.title }
                )
                .frame(width: 190)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("屏幕录制权限", "Screen Recording Permission"))
                        .font(.headline)
                    Text(screenshotController.hasScreenRecordingPermission
                        ? L10n.text("已授权，Luma 可以正常截屏。", "Authorized. Luma can capture the screen.")
                        : L10n.text(
                            "未授权。截图只在本机处理，不上传；请在系统设置中允许 Luma 录制屏幕。",
                            "Not authorized. Screenshots are processed on device and never uploaded. Allow Luma in System Settings."
                        ))
                        .font(.caption)
                        .foregroundStyle(screenshotController.hasScreenRecordingPermission ? Color.secondary : Color.orange)
                }
                Spacer()
                Button(L10n.text("打开系统设置", "Open System Settings")) {
                    screenshotController.openScreenRecordingSettings()
                }
                .buttonStyle(LumaTextButtonStyle())
            }

            Divider()

            VStack(alignment: .leading, spacing: 5) {
                Label(
                    L10n.text("滚动截图", "Scroll Capture"),
                    systemImage: "arrow.up.and.down.square"
                )
                .font(.subheadline.weight(.semibold))
                Text(L10n.text(
                    "滚动截图需要手动上下滚动目标内容，Luma 定时抓帧并自动拼接；反复滚回看过的区域不会重复追加，超出已捕获范围时会向上或向下补齐。最大高度约 16,384 px。懒加载、固定表头/表尾或画面突变时可能暂停或拼接不完整，可重新开始。",
                    "Scroll capture follows your manual scrolling in either direction and stitches frames automatically, up to about 16,384 px. Scrolling back over captured content does not duplicate it; new rows are added above or below as needed. Lazy loading, sticky headers/footers, or sudden changes may pause or produce incomplete results; you can restart."
                ))
                .font(.caption)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            }
        }
        .settingsCard()
        .onAppear {
            screenshotController.refreshPermission()
        }
    }
}
