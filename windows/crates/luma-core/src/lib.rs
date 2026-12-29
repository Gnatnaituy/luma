//! Luma 的平台无关核心：领域模型、工具与本地存储。
//!
//! 本 crate 不依赖 UI、网络运行时或任何平台专有 API，可以在普通测试进程里直接运行。
//!
//! 模块速览：
//! - [`settings`]：应用设置与主题/语言枚举
//! - [`clipboard`]：剪贴板历史条目、去重与保留策略
//! - [`calculator`]：安全算术表达式求值（无 `eval`、不 panic）
//! - [`password`]：无模偏差的系统安全随机密码
//! - [`totp`]：Base32、RFC 4226/6238 TOTP、otpauth 解析与账户元数据
//! - [`calendar`]：事件模型与月网格（周一开头、相邻月补齐）
//! - [`code_tools`]：JSON、Base64、URL、Hex、哈希、UUID、时间戳
//! - [`search`]：中英文/拼音/模糊/首字母搜索评分
//! - [`storage`]：安全 JSON 读取与原子写入
//! - [`stocks`] / [`weather`]：行情与天气的数据结构（不做网络调用）
//!
//! 常用类型和函数同时从 crate 根导出，例如：
//! `use luma_core::{Settings, Theme, Language, evaluate, generate_password, parse_otpauth};`

pub mod calculator;
pub mod calendar;
pub mod clipboard;
pub mod code_tools;
pub mod password;
pub mod search;
pub mod settings;
pub mod stocks;
pub mod storage;
pub mod totp;
pub mod util;
pub mod weather;

/// `stock` 是 [`stocks`] 模块的别名，方便按单数形式引用（`luma_core::stock::StockWatchItem`）。
pub use crate::stocks as stock;

pub use calculator::{CalcError, evaluate, format_number};
pub use calendar::{
    CalendarDay, CalendarError, CalendarEvent, MAX_CALENDAR_YEAR, MAX_EVENT_YEAR, MIN_CALENDAR_YEAR,
    MonthGrid, WEEKS_IN_MONTH_GRID, events_in_month, events_on_date, format_calendar_date,
    month_grid, month_grid_with_today, parse_calendar_date, shift_month, today_string,
    weekday_labels,
};
pub use clipboard::{
    ClipboardEntry, ClipboardKind, prune_clipboard_entries, record_clipboard_entry,
};
pub use code_tools::{
    CodeToolError, base64_decode, base64_encode, datetime_to_timestamp, generate_uuid, hex_decode,
    hex_encode, json_format, json_minify, md5_hex, sha1_hex, sha256_hex, sha512_hex,
    timestamp_to_datetime, url_decode, url_encode,
};
pub use password::{PASSWORD_MAX_LENGTH, PasswordError, PasswordOptions, generate_password};
pub use search::{
    bounded_edit_distance, compact, normalize, search_score, search_score_with_keywords,
};
pub use settings::{Language, Settings, Theme};
pub use stocks::{Quote, StockPoint, StockQuote, StockWatchItem};
pub use storage::{StorageError, load_json, save_json_atomic};
pub use totp::{
    Base32Error, OtpAuthDraft, TOTP_MAX_DIGITS, TOTP_MAX_PERIOD, TOTP_MIN_DIGITS, TOTP_MIN_PERIOD,
    TOTP_MIN_SECRET_BYTES, TotpAlgorithm, TotpError, TwoFactorAccount, base32_decode, base32_encode,
    base32_normalize, display_code, first_otpauth_link, generate_totp, generate_totp_base32,
    generate_totp_for_account, group_code, hotp, mask_code, parse_otpauth, totp_counter,
    totp_progress, totp_remaining_seconds, validate_totp_params,
};
pub use util::{now_unix_ms, now_unix_secs};
pub use weather::{
    CurrentWeather, DailyWeather, HourlyWeather, WeatherDataSource, WeatherLocation,
    WeatherSnapshot,
};

/// 本 crate 的简要能力自检：调用方可在启动时验证核心纯逻辑可用（不触碰磁盘/网络）。
///
/// 返回 `Ok(())` 表示计算器、TOTP（RFC 6238 向量）、密码生成、哈希与日历网格均可正常工作。
pub fn self_check() -> Result<(), String> {
    let calc = evaluate("1+2*3")
        .map_err(|error| format!("calculator self-check failed: {error}"))?;
    if (calc - 7.0).abs() > f64::EPSILON {
        return Err("calculator self-check returned an unexpected result".to_string());
    }
    let code = generate_totp(
        b"12345678901234567890",
        TotpAlgorithm::Sha1,
        8,
        30,
        59,
    )
    .map_err(|error| format!("totp self-check failed: {error}"))?;
    if code != "94287082" {
        return Err("totp self-check returned an unexpected code".to_string());
    }
    let password = generate_password(&PasswordOptions::default())
        .map_err(|error| format!("password self-check failed: {error}"))?;
    if password.chars().count() != PasswordOptions::default().length {
        return Err("password self-check returned an unexpected length".to_string());
    }
    if sha256_hex("abc") != "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" {
        return Err("hash self-check returned an unexpected digest".to_string());
    }
    let fixed_today = chrono::NaiveDate::from_ymd_opt(2024, 2, 15)
        .ok_or_else(|| "calendar self-check failed: invalid fixed date".to_string())?;
    let grid = month_grid_with_today(2024, 2, fixed_today)
        .map_err(|error| format!("calendar self-check failed: {error}"))?;
    if grid.weeks.len() != 6 || grid.days().count() != 42 {
        return Err("calendar self-check returned an unexpected grid".to_string());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn root_reexports_are_usable() {
        // 常用 API 都能从 crate 根直接引用。
        let settings = Settings::default();
        assert_eq!(settings.theme, Theme::System);
        assert_eq!(settings.language, Language::Zh);
        assert_eq!(evaluate("2+2").unwrap(), 4.0);
        assert_eq!(format_number(0.1 + 0.2), "0.3");
        let entry = ClipboardEntry::new_text("hello", 1);
        assert_eq!(entry.title(Language::Zh), "hello");
        assert_eq!(json_minify("{ \"a\": 1 }").unwrap(), r#"{"a":1}"#);
        assert_eq!(base64_encode("hi"), "aGk=");
        assert_eq!(search_score("calc", "Calculator"), Some(964));
        assert_eq!(group_code("123456"), "123 456");
        assert_eq!(month_grid_with_today(2024, 2, chrono::NaiveDate::from_ymd_opt(2024, 2, 15).unwrap())
            .unwrap()
            .weeks[0][0]
            .date, "2024-01-29");
        let _ = now_unix_ms();
        let _ = now_unix_secs();
        let _ = today_string();
        let _: Quote = StockQuote::default();
        let _ = WeatherDataSource::Automatic;
        let _ = bounded_edit_distance("a", "b", 1);
        let _ = compact("VS Code");
        let _ = normalize("  A  B ");
    }

    #[test]
    fn self_check_passes() {
        assert_eq!(self_check(), Ok(()));
    }
}
