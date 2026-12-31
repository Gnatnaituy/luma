import AppKit
import SwiftUI
import UniformTypeIdentifiers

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
    @ObservedObject var screenshotSettings: ScreenshotSettings
    @ObservedObject var screenshotController: ScreenshotController
    @State private var selection: SettingsSection = .application
    @State var backupMessage = ""
    @State var isConfirmingTwoFactorReset = false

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
        screenshotSettings: ScreenshotSettings,
        screenshotController: ScreenshotController,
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
        self.screenshotSettings = screenshotSettings
        self.screenshotController = screenshotController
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
        case .screenshot:
            screenshotContent
        }
    }
}
