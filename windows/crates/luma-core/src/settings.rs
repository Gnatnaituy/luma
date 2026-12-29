//! 应用设置模型。

use serde::{Deserialize, Serialize};

/// 界面主题。JSON 取值：`light` / `dark` / `system`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Theme {
    Light,
    Dark,
    #[default]
    System,
}

impl Theme {
    pub const ALL: [Theme; 3] = [Theme::Light, Theme::Dark, Theme::System];

    /// 稳定的存储/协议取值。
    pub fn code(self) -> &'static str {
        match self {
            Theme::Light => "light",
            Theme::Dark => "dark",
            Theme::System => "system",
        }
    }

    /// 展示名称。
    pub fn title(self, language: Language) -> &'static str {
        match (self, language) {
            (Theme::Light, Language::Zh) => "浅色",
            (Theme::Dark, Language::Zh) => "深色",
            (Theme::System, Language::Zh) => "跟随系统",
            (Theme::Light, Language::En) => "Light",
            (Theme::Dark, Language::En) => "Dark",
            (Theme::System, Language::En) => "System",
        }
    }
}

/// 界面语言。JSON 取值：`zh` / `en`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Language {
    #[default]
    Zh,
    En,
}

impl Language {
    pub const ALL: [Language; 2] = [Language::Zh, Language::En];

    /// 稳定的存储/协议取值：`zh` / `en`。
    pub fn code(self) -> &'static str {
        match self {
            Language::Zh => "zh",
            Language::En => "en",
        }
    }
}

/// 应用设置。未知字段会被忽略，缺失字段回退默认值（前向/后向兼容）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Settings {
    /// 主题，默认跟随系统。
    pub theme: Theme,
    /// 界面语言，默认简体中文。
    pub language: Language,
    /// 用户显示名（用于问候语），默认空串。
    pub display_name: String,
    /// 全局唤起快捷键，默认 `Alt+Space`。
    pub hotkey: String,
    /// 登录时自动启动，默认关闭。
    pub launch_at_login: bool,
    /// 是否显示托盘图标，默认显示。
    pub show_tray_icon: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            theme: Theme::System,
            language: Language::Zh,
            display_name: String::new(),
            hotkey: "Alt+Space".to_string(),
            launch_at_login: false,
            show_tray_icon: true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_are_stable() {
        let settings = Settings::default();
        assert_eq!(settings.theme, Theme::System);
        assert_eq!(settings.language, Language::Zh);
        assert_eq!(settings.display_name, "");
        assert_eq!(settings.hotkey, "Alt+Space");
        assert!(!settings.launch_at_login);
        assert!(settings.show_tray_icon);
    }

    #[test]
    fn serializes_with_expected_codes() {
        let mut settings = Settings::default();
        settings.theme = Theme::Dark;
        settings.language = Language::En;
        settings.display_name = "Ravo".into();
        settings.launch_at_login = true;

        let json = serde_json::to_string(&settings).unwrap();
        assert!(json.contains("\"theme\":\"dark\""), "{json}");
        assert!(json.contains("\"language\":\"en\""), "{json}");
        assert!(json.contains("\"displayName\":\"Ravo\""), "{json}");
        assert!(json.contains("\"launchAtLogin\":true"), "{json}");
        assert!(json.contains("\"hotkey\":\"Alt+Space\""), "{json}");
        assert!(json.contains("\"showTrayIcon\":true"), "{json}");
    }

    #[test]
    fn missing_and_unknown_fields_fall_back_to_defaults() {
        let settings: Settings =
            serde_json::from_str(r#"{"theme":"light","futureOption":42}"#).unwrap();
        assert_eq!(settings.theme, Theme::Light);
        assert_eq!(settings.language, Language::Zh);
        assert_eq!(settings.hotkey, "Alt+Space");
        assert_eq!(settings.display_name, "");
        assert!(settings.show_tray_icon);
        assert!(!settings.launch_at_login);
    }

    #[test]
    fn empty_object_is_all_defaults() {
        let settings: Settings = serde_json::from_str("{}").unwrap();
        assert_eq!(settings, Settings::default());
    }

    #[test]
    fn unknown_theme_is_rejected_for_checked_loading() {
        // load_json 会回退默认；强类型反序列化对未知枚举值报错。
        assert!(serde_json::from_str::<Settings>(r#"{"theme":"neon"}"#).is_err());
    }

    #[test]
    fn enum_titles_and_codes() {
        assert_eq!(Theme::Dark.code(), "dark");
        assert_eq!(Theme::Dark.title(Language::Zh), "深色");
        assert_eq!(Theme::Dark.title(Language::En), "Dark");
        assert_eq!(Language::En.code(), "en");
        assert_eq!(Language::Zh.code(), "zh");
    }
}
