pub mod calendar;
pub mod clipboard;
pub mod code;
pub mod home;
pub mod password;
pub mod search;
pub mod settings;
pub mod twofactor;

pub use home::draw as home;

use chrono::{Local, TimeZone};
use cpui::{IconName, Ui};
use luma_core::calendar::CalendarEvent;
use luma_core::clipboard::{ClipboardEntry, ClipboardKind};
use luma_core::now_unix_ms;

use crate::app::LumaApp;
use crate::theme::Accent;
use crate::ui::empty_state;

pub fn relative_time(ms: i64) -> String {
    let now = now_unix_ms();
    let diff = (now - ms).max(0) / 1000;
    if diff < 45 {
        "刚刚".into()
    } else if diff < 3600 {
        format!("{} 分钟前", (diff / 60).max(1))
    } else if diff < 86_400 {
        format!("{} 小时前", diff / 3600)
    } else if diff < 172_800 {
        "昨天".into()
    } else if diff < 604_800 {
        format!("{} 天前", diff / 86_400)
    } else if let Some(dt) = Local.timestamp_millis_opt(ms).single() {
        dt.format("%m/%d").to_string()
    } else {
        String::new()
    }
}

pub fn clipboard_icon(kind: ClipboardKind) -> (IconName, Accent) {
    match kind {
        ClipboardKind::Text => (IconName::Text, Accent::Sky),
        ClipboardKind::Link => (IconName::Link, Accent::Indigo),
        ClipboardKind::Image => (IconName::Image, Accent::Violet),
        ClipboardKind::File => (IconName::File, Accent::Amber),
    }
}

pub fn clipboard_title(entry: &ClipboardEntry) -> String {
    if entry.kind == ClipboardKind::Link {
        let mut value = entry.text.trim();
        for prefix in ["https://", "http://", "mailto:"] {
            if let Some(rest) = value.strip_prefix(prefix) {
                value = rest;
                break;
            }
        }
        let value = value.strip_prefix("www.").unwrap_or(value);
        let value = value.trim_end_matches('/');
        let mut chars: Vec<char> = value.chars().collect();
        if chars.len() > 44 {
            chars.truncate(43);
            chars.push('…');
        }
        chars.into_iter().collect()
    } else {
        entry.title(luma_core::settings::Language::Zh).to_owned()
    }
}

pub fn event_detail(event: &CalendarEvent) -> String {
    let time = match event.time.as_deref() {
        Some(t) if !t.trim().is_empty() => t,
        _ => "全天",
    };
    if event.note.trim().is_empty() {
        time.to_owned()
    } else {
        format!("{time} · {}", event.note.trim())
    }
}

pub fn parse_month_day(date: &str) -> (String, String) {
    match chrono::NaiveDate::parse_from_str(date, "%Y-%m-%d") {
        Ok(d) => (
            format!("{:02}", d.format("%d")),
            format!("{} 月", d.format("%-m")),
        ),
        Err(_) => ("--".into(), "--".into()),
    }
}

/// 尚未接入的页面使用统一的占位卡片；目前侧栏不会显示这些入口。
pub fn placeholder(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let page = app.page;
    empty_state(
        ui,
        page.icon(),
        page.accent(),
        &format!("{}正在准备中", page.title()),
        "这个功能会在后续版本中接入，本地数据不会受影响。",
    );
}
