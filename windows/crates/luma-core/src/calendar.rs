//! 日历：事件模型、日期校验与月网格（周一开头、固定 6 行、相邻月补齐）。
//!
//! 事件日期一律使用 `YYYY-MM-DD` 字符串，便于界面直接按日期分组与查找；不涉及农历、节假日、
//! ICS 或平台提醒调度。

use std::fmt;

use chrono::{Datelike, Days, Local, NaiveDate, Weekday};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::settings::Language;
use crate::util::now_unix_ms;
pub use crate::util::today_string;

/// 支持的年份下限（含）。
pub const MIN_CALENDAR_YEAR: i32 = 1;
/// 月网格与月份偏移支持的年份上限（含）：留出相邻月补齐空间，保证网格内所有日期都能格式化为 `YYYY-MM-DD`。
pub const MAX_CALENDAR_YEAR: i32 = 9998;
/// 事件日期支持的最大年份（含）：比网格上限多一年，因为 9998-12 的网格尾部会补齐到 9999-01。
pub const MAX_EVENT_YEAR: i32 = 9999;
/// 一个月的网格固定为 6 周。
pub const WEEKS_IN_MONTH_GRID: usize = 6;

/// 日历相关错误；`message(language)` 提供中英文文案，`Display` 默认中文。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CalendarError {
    /// 事件标题为空。
    EmptyTitle,
    /// 日期不是合法的 `YYYY-MM-DD`（或年份超出支持范围：事件 1..=9999，网格 1..=9998）。
    InvalidDate { value: String },
    /// 时间不是合法的 `HH:MM`（24 小时制）。
    InvalidTime { value: String },
    /// 月份不在 1..=12。
    InvalidMonth { month: u32 },
    /// 年份不在 [`MIN_CALENDAR_YEAR`]..=[`MAX_CALENDAR_YEAR`]。
    InvalidYear { year: i32 },
}

impl CalendarError {
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (CalendarError::EmptyTitle, Language::Zh) => "请输入事件标题".to_string(),
            (CalendarError::EmptyTitle, Language::En) => "Enter an event title".to_string(),
            (CalendarError::InvalidDate { value }, Language::Zh) => {
                format!("日期格式无效：{value}（应为 YYYY-MM-DD）")
            }
            (CalendarError::InvalidDate { value }, Language::En) => {
                format!("Invalid date: {value} (expected YYYY-MM-DD)")
            }
            (CalendarError::InvalidTime { value }, Language::Zh) => {
                format!("时间格式无效：{value}（应为 HH:MM）")
            }
            (CalendarError::InvalidTime { value }, Language::En) => {
                format!("Invalid time: {value} (expected HH:MM)")
            }
            (CalendarError::InvalidMonth { month }, Language::Zh) => {
                format!("月份必须在 1 到 12 之间：{month}")
            }
            (CalendarError::InvalidMonth { month }, Language::En) => {
                format!("Month must be between 1 and 12: {month}")
            }
            (CalendarError::InvalidYear { year }, Language::Zh) => {
                format!(
                    "年份需在 {MIN_CALENDAR_YEAR} 到 {MAX_CALENDAR_YEAR} 之间：{year}"
                )
            }
            (CalendarError::InvalidYear { year }, Language::En) => {
                format!(
                    "Year must be between {MIN_CALENDAR_YEAR} and {MAX_CALENDAR_YEAR}: {year}"
                )
            }
        }
    }
}

impl fmt::Display for CalendarError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for CalendarError {}

// MARK: - 日期辅助

fn validate_year_month(year: i32, month: u32) -> Result<(), CalendarError> {
    if !(MIN_CALENDAR_YEAR..=MAX_CALENDAR_YEAR).contains(&year) {
        return Err(CalendarError::InvalidYear { year });
    }
    if !(1..=12).contains(&month) {
        return Err(CalendarError::InvalidMonth { month });
    }
    Ok(())
}

/// 严格解析 `YYYY-MM-DD` 为 `NaiveDate`；允许首尾空白但格式与日期必须真实有效。
pub fn parse_calendar_date(value: &str) -> Result<NaiveDate, CalendarError> {
    let invalid = || CalendarError::InvalidDate {
        value: value.to_string(),
    };
    let trimmed = value.trim();
    let bytes = trimmed.as_bytes();
    if bytes.len() != 10 || bytes[4] != b'-' || bytes[7] != b'-' {
        return Err(invalid());
    }
    if !bytes[..4].iter().all(u8::is_ascii_digit)
        || !bytes[5..7].iter().all(u8::is_ascii_digit)
        || !bytes[8..].iter().all(u8::is_ascii_digit)
    {
        return Err(invalid());
    }
    let year: i32 = trimmed[..4].parse().map_err(|_| invalid())?;
    let month: u32 = trimmed[5..7].parse().map_err(|_| invalid())?;
    let day: u32 = trimmed[8..10].parse().map_err(|_| invalid())?;
    if !(MIN_CALENDAR_YEAR..=MAX_EVENT_YEAR).contains(&year) {
        return Err(invalid());
    }
    NaiveDate::from_ymd_opt(year, month, day).ok_or_else(invalid)
}

/// 把 `NaiveDate` 格式化为 `YYYY-MM-DD`。
pub fn format_calendar_date(date: NaiveDate) -> String {
    date.format("%Y-%m-%d").to_string()
}

fn validate_time(value: &str) -> Result<(), CalendarError> {
    let invalid = || CalendarError::InvalidTime {
        value: value.to_string(),
    };
    let bytes = value.as_bytes();
    if bytes.len() != 5 || bytes[2] != b':' {
        return Err(invalid());
    }
    if !bytes[..2].iter().all(u8::is_ascii_digit) || !bytes[3..].iter().all(u8::is_ascii_digit) {
        return Err(invalid());
    }
    let hour: u32 = value[..2].parse().map_err(|_| invalid())?;
    let minute: u32 = value[3..].parse().map_err(|_| invalid())?;
    if hour > 23 || minute > 59 {
        return Err(invalid());
    }
    Ok(())
}

/// 月份偏移：`delta` 可为负；自动跨年。结果年份超出支持范围时返回 [`CalendarError::InvalidYear`]。
pub fn shift_month(year: i32, month: u32, delta: i32) -> Result<(i32, u32), CalendarError> {
    validate_year_month(year, month)?;
    let total = i64::from(year) * 12 + i64::from(month - 1) + i64::from(delta);
    let new_year = total.div_euclid(12);
    let new_month = total.rem_euclid(12) + 1;
    if new_year < i64::from(MIN_CALENDAR_YEAR) || new_year > i64::from(MAX_CALENDAR_YEAR) {
        return Err(CalendarError::InvalidYear {
            year: new_year.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32,
        });
    }
    Ok((new_year as i32, new_month as u32))
}

// MARK: - 月网格

/// 月历格子里的一天。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarDay {
    /// 当天日期字符串，`YYYY-MM-DD`。
    pub date: String,
    /// 日号（1..=31）；相邻月补齐的格子是自己的日号，例如上月 30 日就是 30。
    pub day: u32,
    /// 是否属于正在显示的月份（`false` 表示相邻月补齐格）。
    pub in_month: bool,
    /// 是否是今天（由 [`month_grid`] / [`month_grid_with_today`] 的 `today` 决定）。
    pub is_today: bool,
    /// 是否周六或周日。
    pub is_weekend: bool,
}

/// 一个月的日历网格。`weeks` 固定 6 行 × 7 列，每行从周一到周日。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MonthGrid {
    pub year: i32,
    pub month: u32,
    /// 6 行 × 7 列，周一起始、相邻月补齐。
    pub weeks: Vec<Vec<CalendarDay>>,
}

impl MonthGrid {
    /// 按行展开的全部 42 个格子（从首行周一到末行周日）。
    pub fn days(&self) -> impl Iterator<Item = &CalendarDay> + '_ {
        self.weeks.iter().flatten()
    }

    /// 按日期字符串查格子（例如 `"2024-02-15"`），不在本网格内返回 `None`。
    pub fn cell(&self, date: &str) -> Option<&CalendarDay> {
        self.days().find(|day| day.date == date)
    }
}

/// 星期表头，周一起始。
pub fn weekday_labels(language: Language) -> [&'static str; 7] {
    match language {
        Language::Zh => ["一", "二", "三", "四", "五", "六", "日"],
        Language::En => ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"],
    }
}

/// 以本地时区的「今天」生成月网格。
pub fn month_grid(year: i32, month: u32) -> Result<MonthGrid, CalendarError> {
    month_grid_with_today(year, month, Local::now().date_naive())
}

/// 生成 `year` 年 `month` 月的月网格（周一开头，固定 6 行，首尾以相邻月补齐）。
///
/// `today` 只用于标记 `is_today`，方便测试时注入固定日期。
pub fn month_grid_with_today(
    year: i32,
    month: u32,
    today: NaiveDate,
) -> Result<MonthGrid, CalendarError> {
    validate_year_month(year, month)?;
    let first = NaiveDate::from_ymd_opt(year, month, 1).ok_or_else(|| CalendarError::InvalidDate {
        value: format!("{year:04}-{month:02}-01"),
    })?;
    let leading_days = i64::from(first.weekday().num_days_from_monday());
    let grid_start = first
        .checked_sub_days(Days::new(leading_days as u64))
        .ok_or_else(|| CalendarError::InvalidDate {
            value: format_calendar_date(first),
        })?;

    let mut weeks = Vec::with_capacity(WEEKS_IN_MONTH_GRID);
    for week in 0..WEEKS_IN_MONTH_GRID {
        let mut days = Vec::with_capacity(7);
        for weekday in 0..7 {
            let offset = (week * 7 + weekday) as u64;
            let date = grid_start
                .checked_add_days(Days::new(offset))
                .ok_or_else(|| CalendarError::InvalidDate {
                    value: format_calendar_date(grid_start),
                })?;
            days.push(CalendarDay {
                date: format_calendar_date(date),
                day: date.day(),
                in_month: date.year() == year && date.month() == month,
                is_today: date == today,
                is_weekend: matches!(date.weekday(), Weekday::Sat | Weekday::Sun),
            });
        }
        weeks.push(days);
    }
    Ok(MonthGrid {
        year,
        month,
        weeks,
    })
}

// MARK: - 事件模型

/// 本地日历事件。
///
/// - `date`：事件日期，严格 `YYYY-MM-DD`；
/// - `time`：可选时间，`HH:MM`（24 小时制）；
/// - 使用 [`CalendarEvent::new`] / [`CalendarEvent::new_at`] 构造可保证 id、时间戳与字段校验；
///   结构体字段为 `pub`，也可以直接构造后调用 [`CalendarEvent::validate`]。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarEvent {
    pub id: Uuid,
    pub title: String,
    /// 事件日期，`YYYY-MM-DD`。
    pub date: String,
    /// 可选时间，`HH:MM`；`None` 表示全天/未指定时间。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub time: Option<String>,
    #[serde(default)]
    pub note: String,
    /// 创建时间（Unix 毫秒）。
    #[serde(default)]
    pub created_at_ms: i64,
}

impl CalendarEvent {
    /// 新建事件（随机 UUID、当前时间）；标题会去掉首尾空白，日期必须是合法的 `YYYY-MM-DD`。
    pub fn new(title: impl Into<String>, date: impl Into<String>) -> Result<Self, CalendarError> {
        Self::new_at(title, date, now_unix_ms())
    }

    /// 新建事件并指定创建时间（Unix 毫秒）。
    pub fn new_at(
        title: impl Into<String>,
        date: impl Into<String>,
        created_at_ms: i64,
    ) -> Result<Self, CalendarError> {
        let event = Self {
            id: Uuid::new_v4(),
            title: title.into().trim().to_string(),
            date: date.into().trim().to_string(),
            time: None,
            note: String::new(),
            created_at_ms,
        };
        event.validate()?;
        Ok(event)
    }

    /// 设置可选时间：传入空串（或纯空白）表示清除时间（`None`），否则去掉首尾空白后保存。
    ///
    /// 该方法**不校验** `HH:MM` 格式，便于链式调用（`event.with_time("09:30").with_note("…")`）；
    /// 非法值会在 [`CalendarEvent::validate`] 时返回 [`CalendarError::InvalidTime`]。需要立即校验时
    /// 请用 [`CalendarEvent::try_with_time`]。
    pub fn with_time(mut self, time: impl Into<String>) -> Self {
        let raw = time.into();
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            self.time = None;
        } else {
            self.time = Some(trimmed.to_string());
        }
        self
    }

    /// 同 [`CalendarEvent::with_time`]，但立即校验时间格式；格式非法返回 [`CalendarError::InvalidTime`]。
    pub fn try_with_time(self, time: impl Into<String>) -> Result<Self, CalendarError> {
        let event = self.with_time(time);
        event.validate()?;
        Ok(event)
    }

    /// 设置备注（原样保存）。
    pub fn with_note(mut self, note: impl Into<String>) -> Self {
        self.note = note.into();
        self
    }

    /// 校验标题非空、日期合法、可选时间合法（非 `None` 时必须是 `HH:MM`）。
    pub fn validate(&self) -> Result<(), CalendarError> {
        if self.title.trim().is_empty() {
            return Err(CalendarError::EmptyTitle);
        }
        parse_calendar_date(&self.date)?;
        if let Some(time) = &self.time {
            validate_time(time.trim())?;
        }
        Ok(())
    }

    /// 解析后的日期值。
    pub fn date_value(&self) -> Result<NaiveDate, CalendarError> {
        parse_calendar_date(&self.date)
    }
}

/// 指定日期（`YYYY-MM-DD`）命中的事件，保持传入顺序；比较按解析后的日期，不受首尾空白影响。
/// 目标日期非法时返回空列表。
pub fn events_on_date<'a>(events: &'a [CalendarEvent], date: &str) -> Vec<&'a CalendarEvent> {
    let Ok(target) = parse_calendar_date(date) else {
        return Vec::new();
    };
    events
        .iter()
        .filter(|event| parse_calendar_date(&event.date).ok() == Some(target))
        .collect()
}

/// 指定年月中所有事件，保持传入顺序；日期非法的条目会被跳过，月份非法时返回空列表。
pub fn events_in_month<'a>(
    events: &'a [CalendarEvent],
    year: i32,
    month: u32,
) -> Vec<&'a CalendarEvent> {
    if !(MIN_CALENDAR_YEAR..=MAX_EVENT_YEAR).contains(&year) || !(1..=12).contains(&month) {
        return Vec::new();
    }
    events
        .iter()
        .filter(|event| {
            parse_calendar_date(&event.date)
                .map(|date| date.year() == year && date.month() == month)
                .unwrap_or(false)
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn date(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).unwrap()
    }

    fn event(title: &str, date: &str) -> CalendarEvent {
        CalendarEvent::new_at(title, date, 1_000).unwrap()
    }

    // MARK: 日期解析

    #[test]
    fn parses_and_formats_strict_dates() {
        for (text, expected) in [
            ("2024-02-29", date(2024, 2, 29)),
            (" 2024-02-29 ", date(2024, 2, 29)),
            ("2000-02-29", date(2000, 2, 29)),
            ("2025-01-01", date(2025, 1, 1)),
            ("0001-01-01", date(1, 1, 1)),
            ("9998-12-31", date(9998, 12, 31)),
            ("9999-12-31", date(9999, 12, 31)),
        ] {
            let parsed = parse_calendar_date(text).unwrap_or_else(|error| panic!("{text}: {error}"));
            assert_eq!(parsed, expected);
            assert_eq!(format_calendar_date(parsed), format!("{:04}-{:02}-{:02}", expected.year(), expected.month(), expected.day()));
        }
    }

    #[test]
    fn rejects_invalid_dates() {
        for bad in [
            "",
            "2024-1-1",
            "24-01-01",
            "2024/01/01",
            "2024-01-01T00:00:00",
            "2024-13-01",
            "2024-00-10",
            "2024-01-00",
            "2024-01-32",
            "2023-02-29",
            "1900-02-29",
            "2100-02-29",
            "abcd-ef-gh",
            "0000-01-01",
            "10000-01-01",
            "2024-01-0a",
        ] {
            assert!(
                matches!(parse_calendar_date(bad), Err(CalendarError::InvalidDate { .. })),
                "{bad:?} should be rejected"
            );
        }
        let error = parse_calendar_date("2024-02-30").unwrap_err();
        assert!(error.to_string().contains("2024-02-30"));
        assert!(error.message(Language::En).contains("YYYY-MM-DD"));
    }

    // MARK: 月网格

    fn assert_grid_invariants(grid: &MonthGrid, today: NaiveDate) {
        assert_eq!(grid.weeks.len(), 6);
        for week in &grid.weeks {
            assert_eq!(week.len(), 7);
        }
        assert_eq!(grid.days().count(), 42);
        let days: Vec<&CalendarDay> = grid.days().collect();
        // 周一开头：首列周一、末列周日。
        let first = parse_calendar_date(&days[0].date).unwrap();
        assert_eq!(first.weekday(), Weekday::Mon, "first cell {}", days[0].date);
        let last = parse_calendar_date(&days[41].date).unwrap();
        assert_eq!(last.weekday(), Weekday::Sun, "last cell {}", days[41].date);
        // 日期连续、字符串均为 YYYY-MM-DD。
        for pair in days.windows(2) {
            let a = parse_calendar_date(&pair[0].date).unwrap();
            let b = parse_calendar_date(&pair[1].date).unwrap();
            assert_eq!(b, a.succ_opt().unwrap(), "{} -> {}", pair[0].date, pair[1].date);
        }
        for (index, cell) in days.iter().enumerate() {
            let parsed = parse_calendar_date(&cell.date).unwrap();
            assert_eq!(cell.date.len(), 10);
            assert_eq!(cell.day, parsed.day());
            assert_eq!(cell.in_month, parsed.year() == grid.year && parsed.month() == grid.month);
            assert_eq!(cell.is_today, parsed == today);
            assert_eq!(
                cell.is_weekend,
                matches!(parsed.weekday(), Weekday::Sat | Weekday::Sun)
            );
            let weekday = index % 7;
            assert_eq!(cell.is_weekend, weekday >= 5, "{}", cell.date);
            assert_eq!(cell.day, parsed.day());
        }
        // 当月 1 号一定在网格中，且 in_month 的格子数量等于当月天数。
        let first_of_month = date(grid.year, grid.month, 1);
        assert!(grid.cell(&format_calendar_date(first_of_month)).is_some());
        let month_days = days.iter().filter(|cell| cell.in_month).count() as u32;
        let next_month = if grid.month == 12 {
            date(grid.year + 1, 1, 1)
        } else {
            date(grid.year, grid.month + 1, 1)
        };
        assert_eq!(month_days, next_month.pred_opt().unwrap().day());
        // 相邻月补齐格子至少出现在首尾之一。
        assert!(days.iter().any(|cell| !cell.in_month));
    }

    #[test]
    fn february_2024_starts_on_thursday_and_includes_leap_day() {
        let today = date(2024, 2, 15);
        let grid = month_grid_with_today(2024, 2, today).unwrap();
        assert_eq!((grid.year, grid.month), (2024, 2));
        assert_grid_invariants(&grid, today);

        // 2024-02-01 是周四 → 网格从 2024-01-29（周一）开始，到 2024-03-10（周日）结束。
        assert_eq!(grid.weeks[0][0].date, "2024-01-29");
        assert_eq!(grid.weeks[0][0].day, 29);
        assert!(!grid.weeks[0][0].in_month);
        assert_eq!(grid.weeks[0][3].date, "2024-02-01");
        assert!(grid.weeks[0][3].in_month);
        assert_eq!(grid.weeks[4][3].date, "2024-02-29");
        assert_eq!(grid.weeks[4][3].day, 29);
        assert!(grid.weeks[4][3].in_month);
        assert_eq!(grid.weeks[4][4].date, "2024-03-01");
        assert!(!grid.weeks[4][4].in_month);
        assert_eq!(grid.weeks[5][6].date, "2024-03-10");
        assert_eq!(grid.days().filter(|cell| cell.in_month).count(), 29);

        let today_cell = grid.cell("2024-02-15").unwrap();
        assert!(today_cell.is_today);
        assert_eq!(today_cell.day, 15);
        assert_eq!(grid.weeks[2][3].date, "2024-02-15");
        assert_eq!(grid.days().filter(|cell| cell.is_today).count(), 1);
        assert!(!grid.cell("2024-02-14").unwrap().is_today);
        // 周六/周日。
        assert!(grid.cell("2024-02-03").unwrap().is_weekend);
        assert!(grid.cell("2024-02-04").unwrap().is_weekend);
        assert!(!grid.cell("2024-02-05").unwrap().is_weekend);
        assert!(grid.cell("2024-01-29").is_some());
        assert!(grid.cell("2024-03-11").is_none());
    }

    #[test]
    fn month_starting_on_monday_still_has_six_weeks() {
        // 2025-09-01 是周一：首格就是 9/1，但仍固定补满 6 行。
        let today = date(2025, 9, 30);
        let grid = month_grid_with_today(2025, 9, today).unwrap();
        assert_grid_invariants(&grid, today);
        assert_eq!(grid.weeks[0][0].date, "2025-09-01");
        assert!(grid.weeks[0][0].in_month);
        assert_eq!(grid.weeks[5][6].date, "2025-10-12");
        assert!(!grid.weeks[5][6].in_month);
        assert_eq!(grid.days().filter(|cell| cell.in_month).count(), 30);
        assert_eq!(grid.days().filter(|cell| cell.is_today).count(), 1);
    }

    #[test]
    fn month_starting_on_sunday_fills_leading_adjacent_days() {
        // 2026-11-01 是周日：整行只有 11/1 属于本月，前 6 格是 10 月。
        let today = date(2026, 11, 1);
        let grid = month_grid_with_today(2026, 11, today).unwrap();
        assert_grid_invariants(&grid, today);
        assert_eq!(grid.weeks[0][6].date, "2026-11-01");
        assert!(grid.weeks[0][6].in_month);
        assert_eq!(grid.weeks[0][0].date, "2026-10-26");
        assert!(!grid.weeks[0][0].in_month);
        assert!(grid.weeks[0][6].is_today);
        assert!(grid.weeks[0][6].is_weekend);
    }

    #[test]
    fn december_and_january_roll_over_years() {
        let today = date(2024, 12, 31);
        let december = month_grid_with_today(2024, 12, today).unwrap();
        assert_grid_invariants(&december, today);
        // 2024-12-01 是周日；首行只有 12/1 属于本月，固定 6 行后网格结尾是 2025-01-05。
        assert_eq!(december.weeks[0][6].date, "2024-12-01");
        assert_eq!(december.weeks[5][6].date, "2025-01-05");
        assert!(december.weeks[5][6].date.starts_with("2025-"));
        assert_eq!(december.cell("2025-01-01").unwrap().in_month, false);

        let today = date(2025, 1, 1);
        let january = month_grid_with_today(2025, 1, today).unwrap();
        assert_grid_invariants(&january, today);
        // 2025-01-01 是周三，首格 2024-12-30。
        assert_eq!(january.weeks[0][0].date, "2024-12-30");
        assert_eq!(january.weeks[0][2].date, "2025-01-01");
        assert!(january.weeks[0][2].is_today);
        assert!(january.weeks[0][0].date.starts_with("2024-"));
    }

    #[test]
    fn today_outside_grid_marks_nothing() {
        let grid = month_grid_with_today(2024, 2, date(2030, 1, 1)).unwrap();
        assert_eq!(grid.days().filter(|cell| cell.is_today).count(), 0);
    }

    #[test]
    fn month_grid_validates_year_and_month() {
        let today = date(2024, 2, 1);
        for month in [0u32, 13, 100, u32::MAX] {
            assert_eq!(
                month_grid_with_today(2024, month, today),
                Err(CalendarError::InvalidMonth { month })
            );
        }
        for year in [0i32, -2024, 9999, 10000] {
            assert_eq!(
                month_grid_with_today(year, 1, today),
                Err(CalendarError::InvalidYear { year })
            );
        }
        assert!(month_grid_with_today(1, 1, date(1, 1, 1)).is_ok());
        assert!(month_grid_with_today(9998, 12, date(9998, 12, 31)).is_ok());
        // 边界年份的网格也全部是 YYYY-MM-DD。
        let earliest = month_grid_with_today(1, 1, date(1, 1, 1)).unwrap();
        assert_eq!(earliest.weeks[0][0].date, "0001-01-01");
        let latest = month_grid_with_today(9998, 12, date(9998, 12, 31)).unwrap();
        for cell in latest.days() {
            assert_eq!(cell.date.len(), 10, "{}", cell.date);
            assert!(parse_calendar_date(&cell.date).is_ok(), "{}", cell.date);
        }
    }

    #[test]
    fn month_grid_uses_local_today() {
        let grid = month_grid(2024, 2).unwrap();
        assert_eq!(grid.weeks.len(), 6);
        assert_eq!(grid.days().count(), 42);
        let today = Local::now().date_naive();
        let today_text = format_calendar_date(today);
        if today.year() == 2024 && today.month() == 2 {
            assert!(grid.cell(&today_text).unwrap().is_today);
        }
    }

    #[test]
    fn weekday_headers_and_shift_month() {
        assert_eq!(weekday_labels(Language::Zh), ["一", "二", "三", "四", "五", "六", "日"]);
        assert_eq!(
            weekday_labels(Language::En),
            ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
        );
        assert_eq!(shift_month(2025, 1, 0), Ok((2025, 1)));
        assert_eq!(shift_month(2025, 1, -1), Ok((2024, 12)));
        assert_eq!(shift_month(2025, 12, 1), Ok((2026, 1)));
        assert_eq!(shift_month(2024, 2, 12), Ok((2025, 2)));
        assert_eq!(shift_month(2024, 3, -14), Ok((2023, 1)));
        assert_eq!(shift_month(2024, 1, -12), Ok((2023, 1)));
        assert_eq!(shift_month(2024, 12, 12), Ok((2025, 12)));
        assert_eq!(shift_month(1, 1, -1), Err(CalendarError::InvalidYear { year: 0 }));
        assert_eq!(
            shift_month(9998, 12, 1),
            Err(CalendarError::InvalidYear { year: 9999 })
        );
        assert_eq!(shift_month(2025, 0, 1), Err(CalendarError::InvalidMonth { month: 0 }));
        assert_eq!(shift_month(2025, 13, 1), Err(CalendarError::InvalidMonth { month: 13 }));
    }

    // MARK: 事件

    #[test]
    fn event_constructors_validate_and_normalize() {
        let created = CalendarEvent::new("  Meeting  ", " 2024-05-01 ").unwrap();
        assert_eq!(created.title, "Meeting");
        assert_eq!(created.date, "2024-05-01");
        assert_eq!(created.time, None);
        assert_eq!(created.note, "");
        assert!(!created.id.is_nil());
        assert!(created.created_at_ms > 0);

        // &String 与 &str 都可以直接传入（与界面层调用方式一致）。
        let owned_title = String::from("Owned");
        let owned_date = String::from("2024-05-02");
        assert_eq!(CalendarEvent::new(&owned_title, &owned_date).unwrap().title, "Owned");
        assert_eq!(CalendarEvent::new(&owned_title, "2024-05-02").unwrap().date, "2024-05-02");

        let fixed = CalendarEvent::new_at("Meeting", "2024-05-01", 123).unwrap();
        assert_eq!(fixed.id.get_version_num(), 4);
        assert_eq!(fixed.created_at_ms, 123);
        assert_eq!(fixed.date_value().unwrap(), date(2024, 5, 1));

        assert_eq!(
            CalendarEvent::new("   ", "2024-05-01").unwrap_err(),
            CalendarError::EmptyTitle
        );
        assert!(matches!(
            CalendarEvent::new("x", "2024-05-32"),
            Err(CalendarError::InvalidDate { .. })
        ));
        assert!(matches!(
            CalendarEvent::new("x", "2024/05/01"),
            Err(CalendarError::InvalidDate { .. })
        ));
    }

    #[test]
    fn event_time_and_note_builders() {
        // with_time / with_note 可直接链式调用；空时间清除为 None。
        let event = CalendarEvent::new_at("Standup", "2024-05-01", 1)
            .unwrap()
            .with_time("09:30")
            .with_note("bring notes");
        assert_eq!(event.time.as_deref(), Some("09:30"));
        assert_eq!(event.note, "bring notes");
        assert_eq!(event.validate(), Ok(()));

        let cleared = event.clone().with_time("   ");
        assert_eq!(cleared.time, None);
        assert_eq!(cleared.validate(), Ok(()));
        let replaced = event.clone().with_time(" 23:59 ");
        assert_eq!(replaced.time.as_deref(), Some("23:59"));
        assert_eq!(replaced.validate(), Ok(()));

        // with_time 不校验格式：非法值保留原样，由 validate / try_with_time 报错。
        for bad in ["9:30", "24:00", "12:60", "1230", "ab:cd", "12:3", "-1:00", "12:00:00"] {
            let candidate = event.clone().with_time(bad);
            assert_eq!(candidate.time.as_deref(), Some(bad), "{bad}");
            assert_eq!(
                candidate.validate(),
                Err(CalendarError::InvalidTime { value: bad.to_string() }),
                "{bad}"
            );
            assert_eq!(
                event.clone().try_with_time(bad),
                Err(CalendarError::InvalidTime { value: bad.to_string() }),
                "{bad}"
            );
        }
        assert!(CalendarEvent::new_at("x", "2024-01-01", 1)
            .unwrap()
            .try_with_time("00:00")
            .is_ok());
        assert_eq!(
            CalendarEvent::new_at("x", "2024-01-01", 1)
                .unwrap()
                .try_with_time("9:30"),
            Err(CalendarError::InvalidTime { value: "9:30".to_string() })
        );
    }

    #[test]
    fn direct_struct_validation_catches_bad_fields() {
        let id = Uuid::new_v4();
        let valid = CalendarEvent {
            id,
            title: "Title".into(),
            date: "2024-05-01".into(),
            time: Some("08:00".into()),
            note: String::new(),
            created_at_ms: 0,
        };
        assert_eq!(valid.validate(), Ok(()));

        let mut empty_title = valid.clone();
        empty_title.title = "  ".into();
        assert_eq!(empty_title.validate(), Err(CalendarError::EmptyTitle));

        let mut bad_date = valid.clone();
        bad_date.date = "2024-02-30".into();
        assert!(matches!(bad_date.validate(), Err(CalendarError::InvalidDate { .. })));

        let mut bad_time = valid.clone();
        bad_time.time = Some("25:00".into());
        assert!(matches!(bad_time.validate(), Err(CalendarError::InvalidTime { .. })));

        let mut empty_time = valid.clone();
        empty_time.time = Some("  ".into());
        assert!(matches!(empty_time.validate(), Err(CalendarError::InvalidTime { .. })));
    }

    #[test]
    fn event_serde_is_camel_case_and_tolerates_optional_fields() {
        let event = CalendarEvent::new_at("Meeting", "2024-05-01", 1234)
            .unwrap()
            .with_time("09:30")
            .with_note("notes");
        let json = serde_json::to_string(&event).unwrap();
        assert!(json.contains("\"date\":\"2024-05-01\""), "{json}");
        assert!(json.contains("\"time\":\"09:30\""), "{json}");
        assert!(json.contains("\"createdAtMs\":1234"), "{json}");
        assert!(json.contains("\"note\":\"notes\""), "{json}");
        let back: CalendarEvent = serde_json::from_str(&json).unwrap();
        assert_eq!(back, event);

        // 没有 time 时省略字段；加载时 time/note/createdAtMs 缺失可回落。
        let all_day = CalendarEvent::new_at("All day", "2024-05-02", 99).unwrap();
        let json = serde_json::to_string(&all_day).unwrap();
        assert!(!json.contains("\"time\""), "{json}");
        let mut value: serde_json::Value = serde_json::from_str(&json).unwrap();
        let object = value.as_object_mut().unwrap();
        object.remove("note");
        object.remove("createdAtMs");
        let partial: CalendarEvent = serde_json::from_value(value).unwrap();
        assert_eq!(partial.time, None);
        assert_eq!(partial.note, "");
        assert_eq!(partial.created_at_ms, 0);
        assert_eq!(partial.title, "All day");
        // id/title/date 缺失则拒绝。
        assert!(serde_json::from_str::<CalendarEvent>(
            r#"{"title":"x","date":"2024-05-01"}"#
        )
        .is_err());
    }

    #[test]
    fn events_on_date_filters_by_exact_day_in_input_order() {
        let events = vec![
            event("First", "2024-05-01"),
            event("Other day", "2024-05-02"),
            event("Second", "2024-05-01"),
        ];
        let on_first = events_on_date(&events, "2024-05-01");
        assert_eq!(
            on_first.iter().map(|event| event.title.as_str()).collect::<Vec<_>>(),
            vec!["First", "Second"]
        );
        let trimmed = events_on_date(&events, " 2024-05-01 ");
        assert_eq!(trimmed.len(), 2);
        assert!(events_on_date(&events, "2024-05-03").is_empty());
        assert!(events_on_date(&events, "not a date").is_empty());
        assert!(events_on_date(&[], "2024-05-01").is_empty());

        // 手工构造的坏日期条目永远不会命中任何日期。
        let mut with_bad = events.clone();
        with_bad.push(CalendarEvent {
            id: Uuid::new_v4(),
            title: "Broken".into(),
            date: "2024-13-01".into(),
            time: None,
            note: String::new(),
            created_at_ms: 0,
        });
        assert_eq!(events_on_date(&with_bad, "2024-05-01").len(), 2);
        assert!(events_on_date(&with_bad, "2024-13-01").is_empty());
    }

    #[test]
    fn events_in_month_filters_and_skips_invalid_dates() {
        let valid = vec![
            event("May 1", "2024-05-01"),
            event("May 31", "2024-05-31"),
            event("June 1", "2024-06-01"),
            event("Next year", "2025-05-01"),
            event("Leap", "2024-02-29"),
        ];
        let may = events_in_month(&valid, 2024, 5);
        assert_eq!(
            may.iter().map(|event| event.title.as_str()).collect::<Vec<_>>(),
            vec!["May 1", "May 31"]
        );
        assert_eq!(events_in_month(&valid, 2024, 2).len(), 1);
        assert!(events_in_month(&valid, 2023, 5).is_empty());
        assert!(events_in_month(&valid, 2024, 0).is_empty());
        assert!(events_in_month(&valid, 2024, 13).is_empty());
        assert!(events_in_month(&[], 2024, 5).is_empty());

        // 手工构造的坏日期条目被跳过，不影响其余事件。
        let mut with_bad = valid.clone();
        with_bad.push(CalendarEvent {
            id: Uuid::new_v4(),
            title: "Broken".into(),
            date: "2024-05-99".into(),
            time: None,
            note: String::new(),
            created_at_ms: 0,
        });
        assert_eq!(events_in_month(&with_bad, 2024, 5).len(), 2);
    }

    #[test]
    fn today_string_is_strict_yyyy_mm_dd() {
        let today = today_string();
        assert_eq!(today.len(), 10);
        assert_eq!(today, format_calendar_date(Local::now().date_naive()));
        let parsed = parse_calendar_date(&today).unwrap();
        assert_eq!(format_calendar_date(parsed), today);
        // 事件可直接使用今天的日期。
        assert!(CalendarEvent::new("Today", today).is_ok());
    }

    #[test]
    fn errors_are_localized() {
        assert_eq!(CalendarError::EmptyTitle.to_string(), "请输入事件标题");
        assert_eq!(CalendarError::EmptyTitle.message(Language::En), "Enter an event title");
        assert_eq!(
            CalendarError::InvalidTime { value: "9:30".into() }.to_string(),
            "时间格式无效：9:30（应为 HH:MM）"
        );
        assert_eq!(
            CalendarError::InvalidMonth { month: 13 }.to_string(),
            "月份必须在 1 到 12 之间：13"
        );
        assert!(CalendarError::InvalidYear { year: 0 }
            .message(Language::En)
            .contains("1 and 9998"));
    }
}
