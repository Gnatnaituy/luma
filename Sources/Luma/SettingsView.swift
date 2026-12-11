import AppKit
import SwiftUI
import UniformTypeIdentifiers

enum SettingsCategory: String, CaseIterable, Identifiable {
    case application
    case plugins

    var id: String { rawValue }

    var title: String {
        switch self {
        case .application: L10n.text("应用设置", "Application")
        case .plugins: L10n.text("插件设置", "Plugins")
        }
    }

    var sections: [SettingsSection] {
        SettingsSection.allCases.filter { $0.category == self }
    }
}

enum SettingsSection: String, CaseIterable, Identifiable {
    case application
    case shortcuts
    case sync
    case pluginKeywords
    case clipboard
    case twoFactor
    case ai
    case translation
    case stocks
    case weather

    var id: String { rawValue }

    var title: String {
        switch self {
        case .application: L10n.text("通用设置", "General")
        case .shortcuts: L10n.text("快捷键管理", "Shortcuts")
        case .sync: L10n.text("局域网同步", "LAN Sync")
        case .pluginKeywords: L10n.text("插件管理", "Plugin Management")
        case .clipboard: L10n.text("剪贴板设置", "Clipboard")
        case .twoFactor: L10n.text("两步验证设置", "Two-Factor")
        case .ai: L10n.text("AI 管理", "AI")
        case .translation: L10n.text("翻译设置", "Translation")
        case .stocks: L10n.text("股票设置", "Stocks")
        case .weather: L10n.text("天气设置", "Weather")
        }
    }

    var category: SettingsCategory {
        switch self {
        case .application, .shortcuts, .sync:
            .application
        case .pluginKeywords, .clipboard, .twoFactor, .ai, .translation, .stocks, .weather:
            .plugins
        }
    }

    var subtitle: String {
        switch self {
        case .application: L10n.text("配置 Luma 的系统集成与显示方式", "Configure Luma's system integration and appearance")
        case .shortcuts: L10n.text("配置全局唤起与关键词快捷键", "Configure global and keyword shortcuts")
        case .sync: L10n.text("与 Android 端在同一局域网内双向同步数据", "Two-way sync with the Android client over your local network")
        case .pluginKeywords: L10n.text("控制插件启用状态与搜索关键词", "Control plugin availability and search keywords")
        case .clipboard: L10n.text("设置图片预览与历史记录的保存方式", "Configure image previews and clipboard history retention")
        case .twoFactor: L10n.text("管理动态口令账户与复制行为", "Manage TOTP accounts and copy behavior")
        case .ai: L10n.text("管理供应商、API 协议、密钥与模型", "Manage providers, API formats, keys, and models")
        case .translation: L10n.text("选择系统翻译、免费 API 或 AI 模型", "Choose Apple Translation, the free API, or a configured AI model")
        case .stocks: L10n.text("设置行情涨跌颜色主题", "Configure market data and price colors")
        case .weather: L10n.text("选择天气预报数据来源", "Choose a weather forecast data source")
        }
    }

    var symbol: String {
        switch self {
        case .application: "app.badge"
        case .shortcuts: "keyboard"
        case .sync: "wifi.router"
        case .pluginKeywords: "text.badge.plus"
        case .clipboard: "clipboard"
        case .twoFactor: "lock.badge.clock"
        case .ai: "brain.head.profile"
        case .translation: "character.bubble"
        case .stocks: "chart.line.uptrend.xyaxis"
        case .weather: "cloud.sun"
        }
    }
}

struct SettingsView: View {
    @ObservedObject var applicationSettings: ApplicationSettings
    @ObservedObject var shortcuts: ShortcutSettings
    @ObservedObject var plugins: PluginSettings
    @ObservedObject var stocks: StockStore
    @ObservedObject var weather: WeatherStore
    @ObservedObject var clipboard: ClipboardMonitor
    @ObservedObject var aiSettings: AISettings
    @ObservedObject var translationSettings: TranslationSettings
    @ObservedObject var twoFactor: TwoFactorStore
    @ObservedObject var sync: SyncSettingsModel
    @State private var selection: SettingsSection = .application
    @State private var backupMessage = ""
    @State private var isConfirmingTwoFactorReset = false

    private var sidebarWidth: CGFloat {
        switch applicationSettings.language {
        case .simplifiedChinese: 180
        case .english: 210
        }
    }

    init(
        applicationSettings: ApplicationSettings,
        shortcuts: ShortcutSettings,
        plugins: PluginSettings,
        stocks: StockStore,
        weather: WeatherStore,
        clipboard: ClipboardMonitor,
        aiSettings: AISettings,
        translationSettings: TranslationSettings,
        twoFactor: TwoFactorStore,
        sync: SyncSettingsModel,
        initialSelection: SettingsSection = .application
    ) {
        self.applicationSettings = applicationSettings
        self.shortcuts = shortcuts
        self.plugins = plugins
        self.stocks = stocks
        self.weather = weather
        self.clipboard = clipboard
        self.aiSettings = aiSettings
        self.translationSettings = translationSettings
        self.twoFactor = twoFactor
        self.sync = sync
        _selection = State(initialValue: initialSelection)
    }

    var body: some View {
        HStack(spacing: 0) {
            sidebar
            Divider()
            detail
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .environment(\.locale, applicationSettings.language.locale)
    }

    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(L10n.text("设置", "Settings"))
                .font(.title3.bold())
                .padding(.horizontal, 14)
                .padding(.top, 18)
                .padding(.bottom, 8)

            ForEach(SettingsCategory.allCases) { category in
                VStack(alignment: .leading, spacing: 6) {
                    Text(category.title)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 10)
                        .padding(.top, category == .application ? 0 : 12)

                    ForEach(category.sections) { section in
                        Button {
                            selection = section
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: section.symbol)
                                    .font(.system(size: 14, weight: .semibold))
                                    .frame(width: 22)
                                Text(section.title)
                                    .font(.system(size: 13, weight: .medium))
                                    .lineLimit(1)
                                Spacer()
                            }
                            .foregroundStyle(selection == section ? Color.accentColor : Color.primary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 9)
                            .contentShape(Rectangle())
                            .background(
                                selection == section ? Color.accentColor.opacity(0.12) : Color.clear,
                                in: RoundedRectangle(cornerRadius: 8)
                            )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            Spacer()
        }
        .padding(.horizontal, 8)
        .frame(width: sidebarWidth)
        .background(Color.primary.opacity(0.025))
        .animation(LumaMotion.quick, value: selection)
    }

    private var detail: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                VStack(alignment: .leading, spacing: 5) {
                    Label(selection.title, systemImage: selection.symbol)
                        .font(.title2.bold())
                    Text(selection.subtitle)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                ZStack(alignment: .topLeading) {
                    settingsContent
                        .id(selection.rawValue)
                        .lumaContentTransition()
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(24)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .animation(LumaMotion.standard, value: selection)
    }

    @ViewBuilder
    private var settingsContent: some View {
        switch selection {
        case .application:
            applicationContent
        case .shortcuts:
            shortcutContent
        case .sync:
            SyncSettingsSection(model: sync)
        case .pluginKeywords:
            pluginContent
        case .clipboard:
            clipboardContent
        case .twoFactor:
            twoFactorContent
        case .ai:
            AIManagementView(settings: aiSettings)
        case .translation:
            TranslationSettingsView(
                settings: translationSettings,
                aiSettings: aiSettings,
                openAISettings: { selection = .ai }
            )
        case .stocks:
            stockContent
        case .weather:
            weatherContent
        }
    }

    private var applicationContent: some View {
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
        }
        .settingsCard()
    }

    private var panelTransparencyPercent: Int {
        Int((applicationSettings.panelTransparency * 100).rounded())
    }

    private var appVersionDescription: String {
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

    private var shortcutContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            mainShortcutContent
            keywordShortcutContent
        }
    }

    private var mainShortcutContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(L10n.text("主快捷键", "Main Shortcut"))
                .font(.headline)

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("打开空白搜索框", "Open an Empty Search"))
                        .font(.headline)
                    Text(L10n.text(
                        "点击右侧按钮，然后按下新的组合键。",
                        "Click the button on the right, then press a new key combination."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                ShortcutRecorder(shortcut: shortcuts.shortcut, onChange: shortcuts.bind)
                    .frame(width: 190, height: 34)
            }

            Divider()

            Label(
                L10n.text(
                    "快捷键至少需要包含 ⌘、⌥ 或 ⌃，修改后立即生效。",
                    "Shortcuts must include ⌘, ⌥, or ⌃. Changes apply immediately."
                ),
                systemImage: "keyboard"
            )
                .font(.caption)
                .foregroundStyle(.secondary)

            if let errorMessage = shortcuts.errorMessage {
                Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.red)
            }
        }
        .settingsCard()
    }

    private var keywordShortcutContent: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(L10n.text("关键词快捷键", "Keyword Shortcuts")).font(.headline)
                Spacer()
                Button {
                    shortcuts.addKeywordBinding()
                } label: {
                    Label(L10n.text("添加", "Add"), systemImage: "plus")
                }
                .buttonStyle(LumaTextButtonStyle())
            }

            if shortcuts.keywordBindings.isEmpty {
                HStack {
                    Spacer()
                    VStack(spacing: 8) {
                        Image(systemName: "keyboard.badge.ellipsis")
                            .font(.system(size: 24))
                            .foregroundStyle(.tertiary)
                        Text(L10n.text("还没有关键词快捷键", "No keyword shortcuts yet"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 24)
                    Spacer()
                }
            } else {
                ForEach(shortcuts.keywordBindings) { binding in
                    keywordRow(binding)
                    if binding.id != shortcuts.keywordBindings.last?.id { Divider() }
                }
            }

            Label(
                L10n.text(
                    "唯一命中时直接进入插件；命中多个结果时展示列表供选择。",
                    "A unique match opens its plugin directly; multiple matches appear in a result list."
                ),
                systemImage: "return"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    private var pluginContent: some View {
        PluginManagementView(plugins: plugins)
    }

    private var clipboardContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("图片预览", "Image Preview"))
                        .font(.headline)
                    Text(L10n.text(
                        "大图会直接铺开截图，不用点开也能大致看清内容；紧凑只保留缩略图，列表更密。",
                        "Large spreads screenshots out so they are recognizable without expanding; Compact keeps thumbnails only for a denser list."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.imagePreviewSize },
                        set: { clipboard.updateImagePreviewSize($0) }
                    ),
                    values: ClipboardImagePreviewSize.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("历史保存时长", "History Retention"))
                        .font(.headline)
                    Text(L10n.text(
                        "超过时长的未收藏记录会自动从本机清理。",
                        "Unfavorited items older than this are removed automatically."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.retentionPeriod },
                        set: { clipboard.updateRetentionPeriod($0) }
                    ),
                    values: ClipboardRetentionPeriod.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("图片存储上限", "Image Storage Limit"))
                        .font(.headline)
                    Text(L10n.text(
                        "达到上限后优先清理最旧的未收藏图片；相同图片只保存一份。",
                        "When the limit is reached, the oldest unfavorited images are removed first. Duplicate images are stored once."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                LumaMenuPicker(
                    selection: Binding(
                        get: { clipboard.storageLimit },
                        set: { clipboard.updateStorageLimit($0) }
                    ),
                    values: ClipboardStorageLimit.allCases,
                    title: { $0.title }
                )
                .frame(width: 150)
            }

            Divider()

            Label(
                L10n.text(
                    "收藏记录不受保存时长限制，只会在手动取消收藏或删除后清理。",
                    "Favorites ignore the retention period and are removed only when unfavorited or deleted."
                ),
                systemImage: "star.fill"
            )
                .font(.caption)
                .foregroundStyle(.secondary)

            Label(
                L10n.text(
                    "缩短保存时长会立即清理已经过期的未收藏记录。",
                    "Reducing retention immediately removes expired unfavorited items."
                ),
                systemImage: "clock.arrow.circlepath"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    private var twoFactorContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("复制后收起面板", "Hide Panel After Copying"))
                        .font(.headline)
                    Text(L10n.text(
                        "复制验证码后立即隐藏 Luma，方便直接粘贴到目标窗口。",
                        "Hide Luma right after copying a code so it can be pasted immediately."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.autoDismissesAfterCopy },
                        set: { twoFactor.autoDismissesAfterCopy = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("隐藏验证码", "Hide Codes"))
                        .font(.headline)
                    Text(L10n.text(
                        "只显示占位符，适合投屏或旁边有人时使用；复制验证码仍然可用。插件的眼睛按钮与 ⌘H 也能随时切换，状态会保留。",
                        "Show placeholders instead of digits — useful when sharing your screen. Copying still works. The eye button in the plugin and ⌘H toggle the same switch, and the choice is remembered."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.hidesCodes },
                        set: { twoFactor.hidesCodes = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("即将失效时提醒", "Highlight Expiring Codes"))
                        .font(.headline)
                    Text(L10n.text(
                        "剩余时间不足 5 秒时把验证码与倒计时环标红。",
                        "Mark codes and countdown rings red when fewer than 5 seconds remain."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Toggle(
                    L10n.text("启用", "Enable"),
                    isOn: Binding(
                        get: { twoFactor.highlightsExpiringCodes },
                        set: { twoFactor.highlightsExpiringCodes = $0 }
                    )
                )
                .toggleStyle(LumaToggleStyle())
            }

            Divider()

            HStack(alignment: .center, spacing: 24) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(L10n.text("账户", "Accounts"))
                        .font(.headline)
                    Text(L10n.text(
                        "共 \(twoFactor.accounts.count) 个账户，密钥保存在 macOS 钥匙串，导出配置时不会包含。",
                        "\(twoFactor.accounts.count) accounts. Secrets live in the macOS Keychain and are never exported."
                    ))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if isConfirmingTwoFactorReset {
                    HStack(spacing: 8) {
                        Button(L10n.text("确认清空", "Clear All"), role: .destructive) {
                            twoFactor.removeAll()
                            isConfirmingTwoFactorReset = false
                        }
                        .buttonStyle(LumaTextButtonStyle(emphasis: .destructive))
                        Button(L10n.text("取消", "Cancel")) {
                            isConfirmingTwoFactorReset = false
                        }
                        .buttonStyle(LumaTextButtonStyle())
                    }
                    .fixedSize()
                } else {
                    Button(L10n.text("清空全部账户", "Clear All Accounts"), role: .destructive) {
                        isConfirmingTwoFactorReset = true
                    }
                    .buttonStyle(LumaTextButtonStyle(emphasis: .destructive))
                    .disabled(twoFactor.accounts.isEmpty)
                }
            }

            if twoFactor.secretsUnavailable {
                Label(
                    L10n.text(
                        "当前无法读取钥匙串，两步验证验证码会暂时不可用；在系统弹窗中选择「始终允许」后即可恢复。",
                        "The Keychain is not readable right now, so codes are temporarily unavailable. Choose \"Always Allow\" in the system prompt to restore access."
                    ),
                    systemImage: "lock.trianglebadge.exclamationmark"
                )
                    .font(.caption)
                    .foregroundStyle(.orange)
            } else if twoFactor.missingSecretCount > 0 {
                Label(
                    L10n.text(
                        "\(twoFactor.missingSecretCount) 个账户在钥匙串里找不到密钥，请在插件中重新添加。",
                        "\(twoFactor.missingSecretCount) accounts have no secret in the Keychain. Add them again in the plugin."
                    ),
                    systemImage: "exclamationmark.triangle.fill"
                )
                    .font(.caption)
                    .foregroundStyle(.orange)
            }

            Label(
                L10n.text(
                    "二维码截图只在本机用 Vision 识别，不会上传到任何服务器。",
                    "QR screenshots are decoded on device with Vision and never leave the Mac."
                ),
                systemImage: "lock.shield"
            )
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    private var stockContent: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(L10n.text("行情数据源", "Market Data Source"))
                .font(.headline)

            HStack(spacing: 8) {
                ForEach(StockDataSource.allCases) { source in
                    LumaSelectionButton(
                        title: source.title,
                        isSelected: stocks.dataSource == source,
                        action: { stocks.setDataSource(source) }
                    )
                }
            }

            Text(stocks.dataSource.subtitle + L10n.text(
                "。切换后请在股票插件中刷新已有记录。",
                ". Refresh existing records in the Stocks plugin after switching."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)

            Divider()

            Text(L10n.text("涨跌颜色", "Price Colors"))
                .font(.headline)

            HStack(spacing: 8) {
                ForEach(StockColorTheme.allCases) { theme in
                    LumaSelectionButton(
                        title: theme.title,
                        isSelected: stocks.colorTheme == theme,
                        action: { stocks.setColorTheme(theme) }
                    )
                }
            }

            Divider()

            HStack(spacing: 10) {
                Text(L10n.text("上涨 +2.35%", "Up +2.35%"))
                    .foregroundStyle(stocks.colorTheme.risingColor)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(stocks.colorTheme.risingColor.opacity(0.1), in: Capsule())
                Text(L10n.text("下跌 -1.28%", "Down -1.28%"))
                    .foregroundStyle(stocks.colorTheme.fallingColor)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(stocks.colorTheme.fallingColor.opacity(0.1), in: Capsule())
            }
            .font(.system(.caption, design: .monospaced).weight(.semibold))

            Text(L10n.text(
                "颜色设置会同时应用到股票列表、涨跌幅和走势图。",
                "The selected colors apply to the stock list, price changes, and charts."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .settingsCard()
    }

    private var weatherContent: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(L10n.text("天气数据源", "Weather Data Source"))
                .font(.headline)

            LumaFlowLayout(horizontalSpacing: 8, verticalSpacing: 8) {
                ForEach(WeatherDataSource.allCases) { source in
                    LumaSelectionButton(
                        title: source.title,
                        isSelected: weather.dataSource == source,
                        action: { weather.setDataSource(source) }
                    )
                }
            }

            Text(weather.dataSource.subtitle + L10n.text(
                "。切换后请在天气插件中刷新已有地点。",
                ". Refresh saved locations in the Weather plugin after switching."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)

            Divider()

            VStack(alignment: .leading, spacing: 8) {
                Label(L10n.text("无需 API Key", "No API Key Required"), systemImage: "checkmark.shield")
                    .font(.subheadline.weight(.semibold))
                Text(L10n.text(
                    "自动模式及四个来源均无需密钥；按地点坐标或最近气象站查询，不会在后台自动轮询。",
                    "Automatic mode and all four sources require no key. Queries use coordinates or the nearest station and never poll in the background."
                ))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .settingsCard()
    }

    @ViewBuilder
    private func keywordRow(_ binding: KeywordShortcutBinding) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                TextField(
                    L10n.text("关键词，例如 json、翻译", "Keyword, e.g. json or translate"),
                    text: Binding(
                        get: {
                            shortcuts.keywordBindings.first(where: { $0.id == binding.id })?.keyword ?? ""
                        },
                        set: { shortcuts.updateKeyword(id: binding.id, keyword: $0) }
                    )
                )
                .textFieldStyle(LumaTextFieldStyle())

                ShortcutRecorder(
                    shortcut: binding.shortcut,
                    onChange: { shortcuts.bindKeywordShortcut(id: binding.id, shortcut: $0) }
                )
                .frame(width: 180, height: 34)

                Button(role: .destructive) {
                    shortcuts.removeKeywordBinding(id: binding.id)
                } label: {
                    Image(systemName: "trash")
                        .foregroundStyle(.red.opacity(0.8))
                }
                .buttonStyle(LumaIconButtonStyle())
                .help(L10n.text("删除", "Delete"))
            }

            if shortcuts.keywordErrorIDs.contains(binding.id) {
                Label(
                    L10n.text(
                        "该快捷键已被占用，原绑定保持不变。",
                        "That shortcut is already in use. The previous binding was kept."
                    ),
                    systemImage: "exclamationmark.triangle.fill"
                )
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.red)
            }
        }
    }
}

/// 插件管理：一行一个插件，点击展开关键词配置；与「AI 管理」的供应商列表同一种列表形态。
struct PluginManagementView: View {
    @ObservedObject var plugins: PluginSettings
    @State private var expandedPlugin: Plugin?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(L10n.text(
                "点击插件可展开关键词配置；停用的插件不会出现在搜索结果中。",
                "Click a plugin to expand its keywords. Disabled plugins are hidden from search."
            ))
                .font(.caption)
                .foregroundStyle(.secondary)

            VStack(alignment: .leading, spacing: 0) {
                ForEach(Plugin.allCases) { plugin in
                    pluginBlock(plugin)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 14)
                        .background(Color.primary.opacity(plugins.isEnabled(plugin) ? 0.025 : 0.012))
                        .overlay(alignment: .leading) {
                            Rectangle()
                                .fill(
                                    plugins.isEnabled(plugin)
                                        ? plugin.tint.opacity(0.72)
                                        : Color.secondary.opacity(0.3)
                                )
                                .frame(width: 3)
                                .padding(.vertical, 14)
                        }
                        // 最后一行不画分隔线，交给外框收口。
                        .overlay(alignment: .bottom) {
                            if plugin != Plugin.allCases.last { Divider() }
                        }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: LumaRadius.card, style: .continuous))
            .overlay { LumaRimStroke(cornerRadius: LumaRadius.card) }
        }
        .animation(LumaMotion.quick, value: expandedPlugin)
    }

    private func pluginBlock(_ plugin: Plugin) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            pluginHeaderRow(plugin)

            if expandedPlugin == plugin {
                keywordEditor(plugin)
                    .padding(.top, 12)
                    .padding(.leading, 46)
            }
        }
    }

    private func pluginHeaderRow(_ plugin: Plugin) -> some View {
        HStack(spacing: 12) {
            // 展开区域只覆盖图标与名称，右侧开关有自己的点击目标。
            Button {
                expandedPlugin = expandedPlugin == plugin ? nil : plugin
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: plugin.symbol)
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(plugin.tint)
                        .frame(width: 34, height: 34)
                        .background(plugin.tint.opacity(0.11), in: RoundedRectangle(cornerRadius: 8))

                    VStack(alignment: .leading, spacing: 2) {
                        Text(plugin.title).font(.subheadline.weight(.semibold))
                        Text(plugin.subtitle).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                    }

                    Image(systemName: "chevron.right")
                        .font(.system(size: 10, weight: .bold))
                        .foregroundStyle(.secondary)
                        .rotationEffect(.degrees(expandedPlugin == plugin ? 90 : 0))

                    Spacer(minLength: 12)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help(expandedPlugin == plugin
                  ? L10n.text("收起关键词", "Collapse")
                  : L10n.text("展开关键词", "Expand"))

            Toggle(
                L10n.text("启用", "Enable"),
                isOn: Binding(
                    get: { plugins.isEnabled(plugin) },
                    set: { plugins.setEnabled($0, for: plugin) }
                )
            )
            .toggleStyle(LumaToggleStyle())
        }
    }

    private func keywordEditor(_ plugin: Plugin) -> some View {
        let configuration = plugins.configuration(for: plugin)
        return VStack(alignment: .leading, spacing: 8) {
            Text(L10n.text("关键词", "Keywords"))
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)

            LazyVGrid(
                columns: [GridItem(.adaptive(minimum: 120, maximum: 180), spacing: 8)],
                alignment: .leading,
                spacing: 8
            ) {
                ForEach(configuration.keywords.indices, id: \.self) { index in
                    TextField(
                        L10n.text("关键词", "Keyword"),
                        text: Binding(
                            get: {
                                let current = plugins.keywords(for: plugin)
                                return current.indices.contains(index) ? current[index] : ""
                            },
                            set: { plugins.updateKeyword(for: plugin, at: index, value: $0) }
                        )
                    )
                    .textFieldStyle(LumaTextFieldStyle())
                }

                Button {
                    plugins.addKeyword(to: plugin)
                } label: {
                    Label(L10n.text("新增关键词", "Add Keyword"), systemImage: "plus")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(LumaTextButtonStyle(height: 28))
            }
        }
    }
}

extension View {
    /// 设置页统一的分组容器：左右留白 + 底部发丝线。所有设置分区共用同一种节奏。
    func settingsCard() -> some View {
        padding(.horizontal, 4)
            .padding(.vertical, 16)
            .overlay(alignment: .bottom) { Divider() }
    }
}
