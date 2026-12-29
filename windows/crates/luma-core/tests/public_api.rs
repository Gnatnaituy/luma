//! 集成测试：只通过 `luma_core` 的公开 API 使用核心能力，模拟 `luma-app` 的调用方式。

use std::fs;
use std::path::PathBuf;

use luma_core::calendar::{
    events_on_date, month_grid, shift_month, weekday_labels, CalendarEvent,
};
use luma_core::clipboard::{
    prune_clipboard_entries, record_clipboard_entry, ClipboardEntry, ClipboardKind,
};
use luma_core::code_tools::{
    base64_decode, base64_encode, datetime_to_timestamp, generate_uuid, hex_decode, hex_encode,
    json_format, json_minify, md5_hex, sha256_hex, timestamp_to_datetime, url_decode, url_encode,
};
use luma_core::settings::{Language, Settings, Theme};
use luma_core::stock::StockWatchItem;
use luma_core::stocks::{Quote, StockQuote};
use luma_core::storage::{load_json, save_json_atomic};
use luma_core::totp::{
    base32_normalize, generate_totp_for_account, parse_otpauth, totp_progress,
    totp_remaining_seconds, OtpAuthDraft, TotpAlgorithm, TwoFactorAccount,
};
use luma_core::weather::{WeatherDataSource, WeatherLocation, WeatherSnapshot};
use luma_core::{
    evaluate, format_number, generate_password, now_unix_ms, now_unix_secs, search_score,
    search_score_with_keywords, today_string, PasswordOptions,
};

fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "luma-core-public-api-{tag}-{}-{}",
        std::process::id(),
        generate_uuid()
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn app_state_round_trips_through_storage() {
    let dir = temp_dir("state");
    let path = dir.join("luma").join("state.json");
    let mut settings = Settings::default();
    settings.theme = Theme::Dark;
    settings.language = Language::Zh;
    settings.display_name = "Ravooo".into();
    settings.hotkey = "Ctrl+Shift+Space".into();
    settings.launch_at_login = true;
    settings.show_tray_icon = false;

    let mut clipboard = vec![
        ClipboardEntry::new_link("https://github.com/Gnatnaituy/luma", 1_000),
        ClipboardEntry::new_text("你好，Luma", 900),
    ];
    clipboard[1].is_favorite = true;
    let event = CalendarEvent::new(&String::from("评审"), &today_string())
        .expect("today is a valid date")
        .with_time("09:30")
        .with_note("带上稿子");
    let account = TwoFactorAccount::new("GitHub", "ravooo", TotpAlgorithm::Sha1, 6, 30).unwrap();
    let watch = StockWatchItem::new("0700.HK", "hk00700", "腾讯控股", "港股", "HKD");
    let weather = WeatherLocation {
        id: 1816670,
        name: "Beijing".into(),
        admin1: "Beijing".into(),
        country: "China".into(),
        latitude: 39.9075,
        longitude: 116.3972,
        timezone: "Asia/Shanghai".into(),
    };

    #[derive(Debug, serde::Serialize, serde::Deserialize, Default, PartialEq)]
    #[serde(default, rename_all = "camelCase")]
    struct State {
        settings: Settings,
        clipboard: Vec<ClipboardEntry>,
        events: Vec<CalendarEvent>,
        two_factor: Vec<TwoFactorAccount>,
        watchlist: Vec<StockWatchItem>,
        weather_locations: Vec<WeatherLocation>,
    }

    let state = State {
        settings,
        clipboard,
        events: vec![event],
        two_factor: vec![account],
        watchlist: vec![watch],
        weather_locations: vec![weather],
    };
    save_json_atomic(&path, &state).unwrap();

    // 原始 JSON 使用 camelCase 字段名。
    let text = fs::read_to_string(&path).unwrap();
    assert!(text.contains("\"launchAtLogin\": true"), "{text}");
    assert!(text.contains("\"twoFactor\""), "{text}");
    assert!(text.contains("\"createdAtMs\""), "{text}");
    assert!(!text.contains("secret"), "secret must never enter state: {text}");

    let loaded: State = load_json(&path);
    assert_eq!(loaded, state);

    // 损坏文件回退默认值而不是 panic。
    fs::write(&path, b"{broken").unwrap();
    let fallback: State = load_json(&path);
    assert_eq!(fallback, State::default());

    fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn clipboard_flow_matches_app_usage() {
    let mut entries: Vec<ClipboardEntry> = Vec::new();
    let first = ClipboardEntry::new_text("hello", 100);
    let first_id = first.id;
    record_clipboard_entry(&mut entries, first, 200);
    entries[0].is_favorite = true;
    record_clipboard_entry(&mut entries, ClipboardEntry::new_link("https://example.com", 200), 200);
    // 重复内容：复用旧 id、保留收藏并移到最前。
    record_clipboard_entry(&mut entries, ClipboardEntry::new_text("hello", 300), 200);
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0].id, first_id);
    assert!(entries[0].is_favorite);
    assert_eq!(entries[0].copied_at_ms, 300);
    assert_eq!(entries[1].kind, ClipboardKind::Link);
    assert!(entries[0].matches_query("HELLO"));
    assert_eq!(entries[0].title(Language::Zh), "hello");

    prune_clipboard_entries(&mut entries, 250);
    // "hello" 因收藏保留；链接条目早于 cutoff 且未收藏，被清理。
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].text, "hello");
}

#[test]
fn calendar_flow_matches_app_usage() {
    let today = today_string();
    let title = String::from("评审");
    let event = CalendarEvent::new(&title, &today)
        .unwrap()
        .with_time("10:00")
        .with_note("备注");
    assert_eq!(event.time.as_deref(), Some("10:00"));
    assert_eq!(event.validate(), Ok(()));
    assert!(CalendarEvent::new("x", "2024-02-30").is_err());

    let grid = month_grid(2024, 2).unwrap();
    assert_eq!(grid.weeks.len(), 6);
    assert_eq!(grid.weeks[0][0].date, "2024-01-29");
    assert_eq!(grid.days().count(), 42);
    let labels = weekday_labels(Language::Zh);
    assert_eq!(labels.len(), 7);
    assert_eq!(labels[0], "一");
    assert_eq!(shift_month(2025, 1, -1), Ok((2024, 12)));
    assert_eq!(events_on_date(std::slice::from_ref(&event), &today).len(), 1);
}

#[test]
fn totp_flow_matches_app_usage() {
    let uri = "otpauth://totp/GitHub:ravooo?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&digits=6&period=30";
    let draft = parse_otpauth(uri).unwrap();
    draft.validated().unwrap();
    let account = draft.to_account().unwrap();
    let secret = base32_normalize(&draft.secret);
    assert_eq!(secret, "JBSWY3DPEHPK3PXP");

    // RFC 6238 SHA-1 向量：t=59 → 94287082（8 位），六位验证码为其后六位。
    let bytes = luma_core::base32_decode("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ").unwrap();
    let code = luma_core::generate_totp(&bytes, TotpAlgorithm::Sha1, 8, 30, 59).unwrap();
    assert_eq!(code, "94287082");
    let six = generate_totp_for_account(&account, &secret, 1_700_000_000).unwrap();
    assert_eq!(six.len(), 6);
    assert!(six.chars().all(|ch| ch.is_ascii_digit()));

    assert_eq!(totp_remaining_seconds(account.period, 0), 30);
    assert_eq!(totp_progress(account.period, 0), 0.0);

    let manual = OtpAuthDraft {
        issuer: "ACME".into(),
        name: "alice".into(),
        secret: "jbsw y3dp ehpk 3pxp".into(),
        algorithm: TotpAlgorithm::Sha256,
        digits: 8,
        period: 60,
    };
    let manual_account = manual.to_account().unwrap();
    assert_eq!(manual_account.issuer, "ACME");
    assert_eq!(manual_account.digits, 8);
    assert!(parse_otpauth("no link").is_err());
}

#[test]
fn tools_flow_matches_app_usage() {
    // 计算器
    assert_eq!(evaluate("2+3*4").unwrap(), 14.0);
    assert_eq!(format_number(evaluate("0.1+0.2").unwrap()), "0.3");
    assert!(evaluate("1/0").is_err());

    // 密码
    let options = PasswordOptions {
        length: 20,
        ..PasswordOptions::default()
    };
    let password = generate_password(&options).unwrap();
    assert_eq!(password.chars().count(), 20);
    assert!(generate_password(&PasswordOptions::new(3)).is_err());

    // 编码小助手
    assert_eq!(base64_decode(&base64_encode("你好 Luma")).unwrap(), "你好 Luma");
    assert_eq!(url_decode(&url_encode("a b&c=你好")).unwrap(), "a b&c=你好");
    assert_eq!(hex_decode(&hex_encode("Hi")).unwrap(), "Hi");
    assert_eq!(json_minify(&json_format(r#"{"b":1,"a":2}"#).unwrap()).unwrap(), r#"{"a":2,"b":1}"#);
    assert_eq!(sha256_hex("abc").len(), 64);
    assert_eq!(md5_hex("abc").len(), 32);
    assert_eq!(generate_uuid().len(), 36);
    let stamp = timestamp_to_datetime("1714564800").unwrap();
    assert_eq!(datetime_to_timestamp(&stamp).unwrap(), 1_714_564_800);
    assert!(base64_decode("!!!").is_err());

    // 搜索
    assert_eq!(search_score("calc", "Calculator"), Some(964));
    assert_eq!(search_score("jsq", "计算器"), Some(820));
    assert_eq!(search_score_with_keywords("editor", "VS Code", &["Editor", "vscode"]), Some(1000));

    // 行情/天气模型
    let item = StockWatchItem::new("AAPL", "usAAPL", "Apple", "美股", "USD");
    let placeholder: Quote = StockQuote::placeholder(&item);
    assert_eq!(placeholder.name, "Apple");
    assert_eq!(WeatherSnapshot::default().fetched_at_ms, 0);
    assert_eq!(WeatherDataSource::from_code("openMeteo"), Some(WeatherDataSource::OpenMeteo));

    // 时间辅助
    assert!(now_unix_ms() > 0);
    assert!(now_unix_secs() > 0);
    assert_eq!(today_string().len(), 10);
    assert_eq!(luma_core::self_check(), Ok(()));
}
