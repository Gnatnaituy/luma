import AppKit
import SwiftUI
import UniformTypeIdentifiers

extension SettingsView {
    var applicationContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 14) {
                Image(nsImage: LumaStatusIcon.image)
                    .renderingMode(.template)
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("状态栏图标", "Menu Bar Icon"))
                        .font(.headline)
                    Text(L10n.text(
                        "在 macOS 菜单栏显示 Luma，可快速打开或退出应用。",
                        "Show Luma in the macOS menu bar for quick access and quitting."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                Toggle(
                    L10n.text("显示", "Show"),
                    isOn: Binding(
                        get: { applicationSettings.showsStatusBarIcon },
                        set: applicationSettings.setShowsStatusBarIcon
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "power")
                    .font(.system(size: 16, weight: .semibold))
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))
                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("登录时启动", "Launch at Login")).font(.headline)
                    Text(L10n.text(
                        "登录 macOS 后自动在后台启动 Luma。",
                        "Start Luma in the background when you log in to macOS."
                    ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(L10n.text("启用", "Enable"), isOn: Binding(
                    get: { applicationSettings.launchesAtLogin },
                    set: applicationSettings.setLaunchesAtLogin
                ))
                .toggleStyle(LumaToggleStyle())
            }

            if !applicationSettings.loginItemError.isEmpty {
                Label(applicationSettings.loginItemError, systemImage: "exclamationmark.triangle")
                    .font(.caption).foregroundStyle(.red)
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "globe")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("界面语言", "Language"))
                        .font(.headline)
                    Text(L10n.text("切换后立即应用到整个 App。", "Changes apply across the app immediately."))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                HStack(spacing: 8) {
                    ForEach(AppLanguage.allCases) { language in
                        LumaSelectionButton(
                            title: language.title,
                            isSelected: applicationSettings.language == language,
                            action: { applicationSettings.setLanguage(language) }
                        )
                        .frame(minWidth: 90)
                    }
                }
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "rectangle.grid.1x2")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("最近使用排列", "Recent Items Layout"))
                        .font(.headline)
                    Text(L10n.text(
                        "设置首页最近使用的插件与应用排列方式。",
                        "Choose how recent plugins and apps are arranged on the home screen."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                HStack(spacing: 8) {
                    ForEach(RecentSearchDisplayMode.allCases) { mode in
                        LumaSelectionButton(
                            title: mode.title,
                            isSelected: applicationSettings.recentSearchDisplayMode == mode,
                            action: { applicationSettings.setRecentSearchDisplayMode(mode) }
                        )
                        .frame(minWidth: 90)
                        .help(mode.detail)
                    }
                }
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "circle.lefthalf.filled")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("面板透明度", "Panel Transparency"))
                        .font(.headline)
                    Text(L10n.text(
                        "拖动滑块调整面板背景的透明程度，选择时实时预览。",
                        "Drag the slider to adjust the panel background transparency and preview it live."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                VStack(alignment: .trailing, spacing: 6) {
                    Text("\(panelTransparencyPercent)%")
                        .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                        .foregroundStyle(.secondary)
                        .frame(minWidth: 42, alignment: .trailing)
                    // 不用 Slider 的 `step`：0...1 按 0.01 分档会画出 101 条刻度，
                    // 密集到在轨道下方连成一条横线。改为在绑定里取整到 1%，
                    // 既保留原来 1% 的调节粒度，又不显示刻度。
                    Slider(
                        value: Binding(
                            get: { applicationSettings.panelTransparency },
                            set: { applicationSettings.setPanelTransparency(($0 * 100).rounded() / 100) }
                        ),
                        in: 0...1
                    )
                    .frame(width: 210)
                    .accessibilityLabel(L10n.text("面板透明度", "Panel Transparency"))
                }
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "externaldrive")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("配置备份", "Configuration Backup")).font(.headline)
                    Text(L10n.text(
                        "导出设置、自选项、天气地点与日历事件；不会导出 AI 密钥。",
                        "Export settings, watchlists, weather locations, and calendar events. AI keys are excluded."
                    ))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button(L10n.text("导入", "Import")) { importBackup() }.buttonStyle(LumaTextButtonStyle())
                Button(L10n.text("导出", "Export")) { exportBackup() }.buttonStyle(LumaTextButtonStyle())
            }
            if !backupMessage.isEmpty {
                Text(backupMessage).font(.caption).foregroundStyle(.secondary)
            }

            Divider()

            HStack(spacing: 14) {
                Image(systemName: "info.circle")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Color.primary)
                    .frame(width: 34, height: 34)
                    .background(LumaTone.controlFill, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 4) {
                    Text(L10n.text("版本", "Version")).font(.headline)
                    Text(appVersionDescription)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Spacer()
            }

            Divider()

            UpdateCheckSection(embedded: true)
        }
        .settingsCard()
    }

    var panelTransparencyPercent: Int {
        Int((applicationSettings.panelTransparency * 100).rounded())
    }

    var appVersionDescription: String {
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? ""
        guard !version.isEmpty else { return L10n.text("未知版本", "Unknown version") }
        return build.isEmpty
            ? "v\(version)"
            : L10n.text("v\(version)（构建 \(build)）", "v\(version) (build \(build))")
    }

    private func exportBackup() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "Luma-Backup.json"
        panel.allowedContentTypes = [.json]
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try SettingsBackup.export().write(to: url, options: .atomic)
            backupMessage = L10n.text(
                "已导出到 \(url.lastPathComponent)",
                "Exported to \(url.lastPathComponent)"
            )
        } catch {
            backupMessage = L10n.text(
                "导出失败：\(error.localizedDescription)",
                "Export failed: \(error.localizedDescription)"
            )
        }
    }

    private func importBackup() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.json]
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try SettingsBackup.restore(Data(contentsOf: url))
            backupMessage = L10n.text(
                "导入完成，重启 Luma 后全部生效",
                "Import complete. Restart Luma to apply all settings."
            )
        } catch {
            backupMessage = L10n.text(
                "导入失败：\(error.localizedDescription)",
                "Import failed: \(error.localizedDescription)"
            )
        }
    }

}
