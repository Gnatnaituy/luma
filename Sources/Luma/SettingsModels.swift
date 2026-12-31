import Foundation
import SwiftUI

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
    case screenshot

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
        case .screenshot: L10n.text("截图设置", "Screenshot")
        }
    }

    var category: SettingsCategory {
        switch self {
        case .application, .shortcuts, .sync:
            .application
        case .pluginKeywords, .clipboard, .twoFactor, .ai, .translation, .stocks, .weather, .screenshot:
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
        case .screenshot: L10n.text("配置截图快捷键、默认保存方式与权限", "Configure screenshot shortcuts, saving, and permission")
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
        case .screenshot: "camera.viewfinder"
        }
    }
}
