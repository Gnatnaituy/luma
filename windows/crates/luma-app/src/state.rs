use std::collections::HashMap;
use std::path::PathBuf;

use chrono::{Duration, Local};
use luma_core::calendar::CalendarEvent;
use luma_core::clipboard::ClipboardEntry;
use luma_core::now_unix_ms;
use luma_core::settings::{Language, Settings, Theme as ThemeSetting};
use luma_core::stocks::StockWatchItem;
use luma_core::storage::{StorageError, load_json, save_json_atomic};
use luma_core::totp::{TotpAlgorithm, TwoFactorAccount};
use luma_core::weather::WeatherLocation;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

/// 应用持久化的全部非敏感数据。密钥与两步验证 secret 永远不写入这里。
#[derive(Clone, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AppData {
    #[serde(default = "default_schema_version")]
    pub schema_version: u32,
    pub settings: Settings,
    pub clipboard: Vec<ClipboardEntry>,
    pub events: Vec<CalendarEvent>,
    pub two_factor: Vec<TwoFactorAccount>,
    pub watchlist: Vec<StockWatchItem>,
    pub weather_locations: Vec<WeatherLocation>,
    pub selected_weather_location: Option<i64>,
    pub device_id: String,
}

impl Default for AppData {
    fn default() -> Self {
        Self {
            schema_version: 1,
            settings: Settings::default(),
            clipboard: Vec::new(),
            events: Vec::new(),
            two_factor: Vec::new(),
            watchlist: Vec::new(),
            weather_locations: Vec::new(),
            selected_weather_location: None,
            device_id: String::new(),
        }
    }
}

impl AppData {
    pub fn load() -> Self {
        let path = data_file();
        let mut data: Self = load_json(&path);
        let mut changed = false;
        if data.device_id.is_empty() {
            data.device_id = Uuid::new_v4().to_string();
            changed = true;
        }
        // 首次启动使用不会和输入法切换冲突的默认全局快捷键。
        if data.settings.hotkey == "Alt+Space" || data.settings.hotkey.is_empty() {
            data.settings.hotkey = "Ctrl+Shift+Space".into();
            changed = true;
        }
        if data.settings.display_name.trim().is_empty() {
            data.settings.display_name = default_display_name();
            changed = true;
        }
        if changed {
            let _ = data.save();
        }
        data
    }

    pub fn save(&self) -> Result<(), StorageError> {
        save_json_atomic(data_file(), self)
    }

    /// 演示数据只存在于内存，绝不写回用户数据目录。
    pub fn demo() -> Self {
        let now = Local::now();
        let today = now.format("%Y-%m-%d").to_string();
        let tomorrow = (now + Duration::days(1)).format("%Y-%m-%d").to_string();
        let later = (now + Duration::days(2)).format("%Y-%m-%d").to_string();
        let ms = now_unix_ms();

        let mut clipboard = vec![
            ClipboardEntry::new_link("https://github.com/Gnatnaituy/luma", ms - 120_000),
            ClipboardEntry::new_text("明天下午三点，和设计团队过一遍新版启动器。", ms - 680_000),
            ClipboardEntry::new_text("#F5F6F8 · 柔和的灰白色，适合做卡片底色。", ms - 1_600_000),
            ClipboardEntry::new_text(
                "所有顺手的小工具，一个入口。搜索、剪贴板、日历与本地工具，都在这里。",
                ms - 2_800_000,
            ),
            ClipboardEntry::new_text("luma://pair?v=2&id=3f2a9c1b", ms - 7_200_000),
        ];
        // 给第一条演示剪贴板加星，展示收藏状态。
        if let Some(entry) = clipboard.last_mut() {
            entry.is_favorite = true;
        }
        clipboard.sort_by_key(|e| std::cmp::Reverse(e.copied_at_ms));

        let events = vec![
            CalendarEvent::new_at("整理本周计划", &today, ms - 40_000_000)
                .expect("demo date")
                .with_time("10:00")
                .with_note("把最重要的事放在上午，留出整块专注时间。"),
            CalendarEvent::new_at("和设计团队评审启动器", &today, ms - 30_000_000)
                .expect("demo date")
                .with_time("15:00")
                .with_note("带上新的动效稿和空状态方案。"),
            CalendarEvent::new_at("给家里打个电话", &tomorrow, ms - 20_000_000)
                .expect("demo date")
                .with_time("20:00"),
            CalendarEvent::new_at("周末去江边走走", &later, ms - 10_000_000)
                .expect("demo date")
                .with_time("09:30"),
        ];

        let github = TwoFactorAccount::new("GitHub", "ravooo", TotpAlgorithm::Sha1, 6, 30)
            .expect("demo account");
        let cloudflare =
            TwoFactorAccount::new("Cloudflare", "个人账户", TotpAlgorithm::Sha256, 6, 30)
                .expect("demo account");

        Self {
            schema_version: 1,
            settings: Settings {
                theme: ThemeSetting::Light,
                language: Language::Zh,
                display_name: "Ravooo".into(),
                hotkey: "Ctrl+Shift+Space".into(),
                launch_at_login: true,
                show_tray_icon: true,
            },
            clipboard,
            events,
            two_factor: vec![github, cloudflare],
            watchlist: Vec::new(),
            weather_locations: Vec::new(),
            selected_weather_location: None,
            device_id: "3f2a9c1b-4c1e-4d8e-9b5a-8e6f0a1b2c3d".into(),
        }
    }

    pub fn demo_secrets(&self) -> HashMap<String, String> {
        let mut secrets = HashMap::new();
        for (index, account) in self.two_factor.iter().enumerate() {
            let secret = if index % 2 == 0 {
                "JBSWY3DPEHPK3PXP"
            } else {
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
            };
            secrets.insert(account.id.to_string(), secret.to_owned());
        }
        secrets
    }
}

fn default_schema_version() -> u32 {
    1
}

pub fn data_file() -> PathBuf {
    luma_platform_windows::data_dir().join("state.json")
}

fn default_display_name() -> String {
    std::env::var("USERNAME")
        .or_else(|_| std::env::var("USER"))
        .ok()
        .filter(|name| !name.trim().is_empty())
        .unwrap_or_else(|| "朋友".into())
}

pub fn greeting_prefix() -> &'static str {
    let hour = Local::now().hour();
    match hour {
        5..=10 => "早上好",
        11..=13 => "中午好",
        14..=17 => "下午好",
        18..=22 => "晚上好",
        _ => "夜深了",
    }
}

use chrono::Timelike;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn demo_data_is_complete_and_secrets_are_separate() {
        let demo = AppData::demo();
        assert_eq!(demo.clipboard.len(), 5);
        assert_eq!(demo.events.len(), 4);
        assert_eq!(demo.two_factor.len(), 2);
        assert!(!demo.device_id.is_empty());
        let secrets = demo.demo_secrets();
        for account in &demo.two_factor {
            assert!(secrets.contains_key(&account.id.to_string()));
        }
        // 2FA 元数据本身不携带 secret 字段；secret 只经演示内存映射提供。
        let json = serde_json::to_string(&demo).expect("serialize demo");
        assert!(!json.contains("JBSWY3DPEHPK3PXP"));
    }
}
