//! 跨模块共用的小工具：时间辅助。

use chrono::Local;

/// 当前 Unix 时间（毫秒）。
pub fn now_unix_ms() -> i64 {
    // 取系统时间；极端情况下（系统时间早于 1970）回退到 0，而不是 panic。
    let millis = Local::now().timestamp_millis();
    if millis < 0 { 0 } else { millis }
}

/// 当前 Unix 时间（秒）。
pub fn now_unix_secs() -> i64 {
    let seconds = Local::now().timestamp();
    if seconds < 0 { 0 } else { seconds }
}

/// 本地时区的今天，`YYYY-MM-DD`。
pub fn today_string() -> String {
    Local::now().date_naive().format("%Y-%m-%d").to_string()
}
