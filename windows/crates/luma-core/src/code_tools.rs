//! 编码小助手：JSON、Base64、URL、Hex、哈希、UUID 与时间戳（全部为纯文本变换）。

use std::fmt;

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use chrono::{DateTime, Local, NaiveDate, NaiveDateTime, TimeZone};
use md5::Md5;
use serde_json::Value;
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};

use crate::settings::Language;

/// 编码小助手的错误；`message(language)` 给出中英文文案，`Display` 默认中文。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CodeToolError {
    /// JSON 解析失败，附带行列号与解析器说明。
    InvalidJson {
        line: usize,
        column: usize,
        message: String,
    },
    /// 不是合法的标准 Base64。
    InvalidBase64,
    /// 不是合法的十六进制字符串（奇数位、空串或含非十六进制字符）。
    InvalidHex,
    /// URL 百分号编码格式错误（`%` 后不是两位十六进制数）。
    InvalidUrlEncoding,
    /// 解码得到的字节不是合法 UTF-8 文本。
    InvalidUtf8,
    /// 无法解析为 Unix 时间戳。
    InvalidTimestamp,
    /// 无法识别为支持的日期格式。
    InvalidDate,
}

impl CodeToolError {
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (CodeToolError::InvalidJson { line, column, message }, Language::Zh) => {
                format!("JSON 解析失败（第 {line} 行，第 {column} 列）：{message}")
            }
            (CodeToolError::InvalidJson { line, column, message }, Language::En) => {
                format!("Invalid JSON (line {line}, column {column}): {message}")
            }
            (CodeToolError::InvalidBase64, Language::Zh) => "不是合法的 Base64".to_string(),
            (CodeToolError::InvalidBase64, Language::En) => "Not valid Base64".to_string(),
            (CodeToolError::InvalidHex, Language::Zh) => {
                "不是合法的十六进制（长度需为偶数）".to_string()
            }
            (CodeToolError::InvalidHex, Language::En) => {
                "Not valid hexadecimal (the length must be even)".to_string()
            }
            (CodeToolError::InvalidUrlEncoding, Language::Zh) => {
                "不是合法的 URL 编码（% 后需要两位十六进制）".to_string()
            }
            (CodeToolError::InvalidUrlEncoding, Language::En) => {
                "Not valid URL encoding (each % must be followed by two hex digits)".to_string()
            }
            (CodeToolError::InvalidUtf8, Language::Zh) => "解码结果不是 UTF-8 文本".to_string(),
            (CodeToolError::InvalidUtf8, Language::En) => {
                "Decoded bytes are not valid UTF-8 text".to_string()
            }
            (CodeToolError::InvalidTimestamp, Language::Zh) => {
                "请输入 Unix 时间戳（秒或毫秒）".to_string()
            }
            (CodeToolError::InvalidTimestamp, Language::En) => {
                "Enter a Unix timestamp in seconds or milliseconds".to_string()
            }
            (CodeToolError::InvalidDate, Language::Zh) => {
                "无法识别日期，试试 2024-05-01 或 2024-05-01T12:00:00Z".to_string()
            }
            (CodeToolError::InvalidDate, Language::En) => {
                "Unrecognized date; try 2024-05-01 or 2024-05-01T12:00:00Z".to_string()
            }
        }
    }
}

impl fmt::Display for CodeToolError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for CodeToolError {}

const HEX_LOWER: &[u8; 16] = b"0123456789abcdef";
const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";

fn hex_digit(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

fn bytes_to_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(HEX_LOWER[(byte >> 4) as usize] as char);
        out.push(HEX_LOWER[(byte & 0x0f) as usize] as char);
    }
    out
}

// MARK: - JSON

/// 递归按键名（Unicode 码点序）排序对象字段，保证输出稳定且不依赖 serde_json 的 map 后端。
fn sorted_json(value: &Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            let mut sorted = serde_json::Map::with_capacity(map.len());
            for key in keys {
                if let Some(child) = map.get(key) {
                    sorted.insert(key.clone(), sorted_json(child));
                }
            }
            Value::Object(sorted)
        }
        Value::Array(items) => Value::Array(items.iter().map(sorted_json).collect()),
        other => other.clone(),
    }
}

fn parse_json(input: &str) -> Result<Value, CodeToolError> {
    let text = input.trim_start_matches('\u{feff}');
    let value: Value = serde_json::from_str(text).map_err(|error| CodeToolError::InvalidJson {
        line: error.line(),
        column: error.column(),
        message: error.to_string(),
    })?;
    Ok(sorted_json(&value))
}

fn json_error(error: serde_json::Error) -> CodeToolError {
    CodeToolError::InvalidJson {
        line: error.line(),
        column: error.column(),
        message: error.to_string(),
    }
}

/// 美化 JSON（2 空格缩进、对象键按码点排序、不转义非 ASCII 字符）。
pub fn json_format(input: &str) -> Result<String, CodeToolError> {
    let value = parse_json(input)?;
    serde_json::to_string_pretty(&value).map_err(json_error)
}

/// 压缩 JSON（去掉所有非必要空白、对象键按码点排序）。
pub fn json_minify(input: &str) -> Result<String, CodeToolError> {
    let value = parse_json(input)?;
    serde_json::to_string(&value).map_err(json_error)
}

// MARK: - Base64

/// 标准 Base64 编码（带 `=` 填充，UTF-8 输入）。
pub fn base64_encode(input: &str) -> String {
    STANDARD.encode(input.as_bytes())
}

/// 标准 Base64 解码为 UTF-8 文本。
///
/// 容忍空白（空格、换行等）与省略/不完整的 `=` 填充；URL-safe 字母表（`-`、`_`）不在此函数支持范围内。
/// 解码结果不是合法 UTF-8 时返回 [`CodeToolError::InvalidUtf8`]。
pub fn base64_decode(input: &str) -> Result<String, CodeToolError> {
    let compact: String = input.chars().filter(|ch| !ch.is_whitespace()).collect();
    if compact.is_empty() {
        return Ok(String::new());
    }
    if compact.len() % 4 == 1 {
        return Err(CodeToolError::InvalidBase64);
    }
    let mut padded = compact;
    // 容忍完全省略或只写了一部分 `=` 的填充（例如 "aGVsbG8"、"YQ="）。
    let remainder = padded.len() % 4;
    if remainder != 0 {
        for _ in 0..(4 - remainder) {
            padded.push('=');
        }
    }
    let bytes = STANDARD
        .decode(padded.as_bytes())
        .map_err(|_| CodeToolError::InvalidBase64)?;
    String::from_utf8(bytes).map_err(|_| CodeToolError::InvalidUtf8)
}

// MARK: - URL

/// 严格的 URL 组件编码（RFC 3986 unreserved 之外的字节全部 `%XX`，大写十六进制；空格编码为 `%20`）。
pub fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for byte in input.as_bytes() {
        let byte = *byte;
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            out.push(byte as char);
        } else {
            out.push('%');
            out.push(HEX_UPPER[(byte >> 4) as usize] as char);
            out.push(HEX_UPPER[(byte & 0x0f) as usize] as char);
        }
    }
    out
}

/// URL 百分号解码为 UTF-8 文本；`+` 保持原样（不当作空格）。
pub fn url_decode(input: &str) -> Result<String, CodeToolError> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' {
            if index + 2 >= bytes.len() {
                return Err(CodeToolError::InvalidUrlEncoding);
            }
            let high = hex_digit(bytes[index + 1]).ok_or(CodeToolError::InvalidUrlEncoding)?;
            let low = hex_digit(bytes[index + 2]).ok_or(CodeToolError::InvalidUrlEncoding)?;
            out.push((high << 4) | low);
            index += 3;
        } else {
            out.push(bytes[index]);
            index += 1;
        }
    }
    String::from_utf8(out).map_err(|_| CodeToolError::InvalidUtf8)
}

// MARK: - Hex

/// UTF-8 文本转小写十六进制字符串。
pub fn hex_encode(input: &str) -> String {
    bytes_to_hex(input.as_bytes())
}

/// 十六进制字符串解码为 UTF-8 文本。
///
/// 容忍空白与 `0x` / `0X` 前缀；有效十六进制位数必须为偶数。解码结果必须是合法 UTF-8。
pub fn hex_decode(input: &str) -> Result<String, CodeToolError> {
    let compact: String = input.chars().filter(|ch| !ch.is_whitespace()).collect();
    let cleaned = compact
        .strip_prefix("0x")
        .or_else(|| compact.strip_prefix("0X"))
        .unwrap_or(&compact);
    if cleaned.is_empty() {
        return Ok(String::new());
    }
    let bytes = cleaned.as_bytes();
    if bytes.len() % 2 != 0 {
        return Err(CodeToolError::InvalidHex);
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    let mut index = 0;
    while index < bytes.len() {
        let high = hex_digit(bytes[index]).ok_or(CodeToolError::InvalidHex)?;
        let low = hex_digit(bytes[index + 1]).ok_or(CodeToolError::InvalidHex)?;
        out.push((high << 4) | low);
        index += 2;
    }
    String::from_utf8(out).map_err(|_| CodeToolError::InvalidUtf8)
}

// MARK: - 哈希

/// SHA-256（UTF-8 字节，小写十六进制）。
pub fn sha256_hex(input: &str) -> String {
    bytes_to_hex(&Sha256::digest(input.as_bytes()))
}

/// SHA-1（UTF-8 字节，小写十六进制）。
pub fn sha1_hex(input: &str) -> String {
    bytes_to_hex(&Sha1::digest(input.as_bytes()))
}

/// SHA-512（UTF-8 字节，小写十六进制）。
pub fn sha512_hex(input: &str) -> String {
    bytes_to_hex(&Sha512::digest(input.as_bytes()))
}

/// MD5（UTF-8 字节，小写十六进制；仅用于校验/兼容场景，不用于安全用途）。
pub fn md5_hex(input: &str) -> String {
    bytes_to_hex(&Md5::digest(input.as_bytes()))
}

// MARK: - UUID

/// 生成随机的 UUID v4（小写、连字符格式）。
pub fn generate_uuid() -> String {
    uuid::Uuid::new_v4().to_string()
}

// MARK: - 时间戳

/// 把 Unix 时间戳（秒，或 13 位毫秒；绝对值 ≥ 1e11 视为毫秒）格式化为带本地时区偏移的
/// RFC 3339 时间（秒精度），例如 `2024-05-01T20:00:00+08:00`（UTC 下为 `...Z`）。
pub fn timestamp_to_datetime(input: &str) -> Result<String, CodeToolError> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err(CodeToolError::InvalidTimestamp);
    }
    let raw: f64 = trimmed.parse().map_err(|_| CodeToolError::InvalidTimestamp)?;
    if !raw.is_finite() {
        return Err(CodeToolError::InvalidTimestamp);
    }
    let seconds = if raw.abs() >= 1e11 { raw / 1000.0 } else { raw };
    let whole = seconds.floor();
    // chrono 的可表示范围远小于 f64 的整数范围；先做粗检查，避免饱和转换。
    if !(-1e12..1e12).contains(&whole) {
        return Err(CodeToolError::InvalidTimestamp);
    }
    let utc = DateTime::from_timestamp(whole as i64, 0).ok_or(CodeToolError::InvalidTimestamp)?;
    let local = utc.with_timezone(&Local);
    Ok(local.to_rfc3339_opts(chrono::SecondsFormat::Secs, true))
}

fn local_timestamp(naive: NaiveDateTime) -> Result<i64, CodeToolError> {
    // earliest()：正常时间与夏令时回拨造成的重复时间都取较早的一次；不存在的本地时间返回 None。
    Local
        .from_local_datetime(&naive)
        .earliest()
        .map(|value| value.timestamp())
        .ok_or(CodeToolError::InvalidDate)
}

/// 把日期文本转换为 Unix 时间戳（秒）。
///
/// 支持：
/// - 带时区的 RFC 3339：`2024-05-01T12:00:00Z`、`2024-05-01T20:00:00+08:00`（可带小数秒）；
/// - 本地时间：`YYYY-MM-DD HH:MM:SS`、`YYYY-MM-DDTHH:MM:SS`、`YYYY/MM/DD HH:MM:SS`、
///   `YYYY-MM-DD HH:MM`、`YYYY-MM-DD`、`YYYY/MM/DD`。
pub fn datetime_to_timestamp(input: &str) -> Result<i64, CodeToolError> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err(CodeToolError::InvalidDate);
    }
    if let Ok(datetime) = DateTime::parse_from_rfc3339(trimmed) {
        return Ok(datetime.timestamp());
    }
    const DATETIME_FORMATS: [&str; 5] = [
        "%Y-%m-%d %H:%M:%S",
        "%Y-%m-%dT%H:%M:%S",
        "%Y/%m/%d %H:%M:%S",
        "%Y-%m-%d %H:%M",
        "%Y-%m-%dT%H:%M",
    ];
    for format in DATETIME_FORMATS {
        if let Ok(naive) = NaiveDateTime::parse_from_str(trimmed, format) {
            return local_timestamp(naive);
        }
    }
    const DATE_FORMATS: [&str; 2] = ["%Y-%m-%d", "%Y/%m/%d"];
    for format in DATE_FORMATS {
        if let Ok(date) = NaiveDate::parse_from_str(trimmed, format) {
            let naive = date.and_hms_opt(0, 0, 0).ok_or(CodeToolError::InvalidDate)?;
            return local_timestamp(naive);
        }
    }
    Err(CodeToolError::InvalidDate)
}

#[cfg(test)]
mod tests {
    use super::*;

    // MARK: JSON

    #[test]
    fn json_format_sorts_keys_and_pretty_prints() {
        let output = json_format(r#"{"b":1,"a":[1,{"z":true,"y":null}],"中文":"你好"}"#).unwrap();
        let expected = "{\n  \"a\": [\n    1,\n    {\n      \"y\": null,\n      \"z\": true\n    }\n  ],\n  \"b\": 1,\n  \"中文\": \"你好\"\n}";
        assert_eq!(output, expected);
    }

    #[test]
    fn json_minify_removes_whitespace() {
        let output = json_minify("{\n  \"b\": 1,\n  \"a\": [ 1, 2 ]\n}").unwrap();
        assert_eq!(output, r#"{"a":[1,2],"b":1}"#);
        assert_eq!(json_minify(" 42 ").unwrap(), "42");
        assert_eq!(json_minify("\"text\"").unwrap(), "\"text\"");
        assert_eq!(json_minify("null").unwrap(), "null");
    }

    #[test]
    fn json_round_trips_and_tolerates_bom() {
        let source = r#"{"name":"Luma","items":[1,2,3],"nested":{"flag":false}}"#;
        // 输出键按码点排序，因此比较的是排序后的规范形式。
        let canonical = r#"{"items":[1,2,3],"name":"Luma","nested":{"flag":false}}"#;
        let formatted = json_format(source).unwrap();
        assert_eq!(json_minify(&formatted).unwrap(), canonical);
        let with_bom = format!("\u{feff}{source}");
        assert_eq!(json_minify(&with_bom).unwrap(), canonical);
    }

    #[test]
    fn json_errors_include_position() {
        let error = json_format("{\n  \"a\": 1,\n  \"b\": \n}").unwrap_err();
        match &error {
            CodeToolError::InvalidJson { line, column, message } => {
                assert_eq!(*line, 4, "{error}");
                assert!(*column >= 1, "{error}");
                assert!(!message.is_empty());
            }
            other => panic!("unexpected error: {other:?}"),
        }
        assert!(error.to_string().contains("JSON 解析失败"));
        assert!(error.message(Language::En).contains("Invalid JSON"));

        assert!(matches!(json_minify(""), Err(CodeToolError::InvalidJson { .. })));
        assert!(matches!(json_format("{bad}"), Err(CodeToolError::InvalidJson { .. })));
        // 尾随垃圾同样拒绝。
        assert!(matches!(json_minify("{} {}"), Err(CodeToolError::InvalidJson { .. })));
        // 嵌套深度过大会被 serde_json 拒绝而不是栈溢出。
        let deep = format!("{}1{}", "[".repeat(200), "]".repeat(200));
        assert!(matches!(json_minify(&deep), Err(CodeToolError::InvalidJson { .. })));
    }

    // MARK: Base64

    #[test]
    fn base64_round_trips_text() {
        let cases = [
            ("", ""),
            ("hello", "aGVsbG8="),
            ("Luma for Windows", "THVtYSBmb3IgV2luZG93cw=="),
            ("你好，世界", "5L2g5aW977yM5LiW55WM"),
            ("a", "YQ=="),
            ("ab", "YWI="),
            ("abc", "YWJj"),
        ];
        for (plain, encoded) in cases {
            assert_eq!(base64_encode(plain), encoded, "encode {plain:?}");
            assert_eq!(base64_decode(encoded).unwrap(), plain, "decode {encoded:?}");
        }
    }

    #[test]
    fn base64_decode_tolerates_whitespace_and_missing_padding() {
        assert_eq!(base64_decode("aGVs bG8=\n").unwrap(), "hello");
        assert_eq!(base64_decode("aGVsbG8").unwrap(), "hello");
        assert_eq!(base64_decode("YQ").unwrap(), "a");
        assert_eq!(base64_decode("YQ=").unwrap(), "a");
        assert_eq!(base64_decode("YWI=").unwrap(), "ab");
        assert_eq!(base64_decode("YWI").unwrap(), "ab");
        assert_eq!(base64_decode("  ").unwrap(), "");
    }

    #[test]
    fn base64_errors_are_specific() {
        assert_eq!(base64_decode("!!!"), Err(CodeToolError::InvalidBase64));
        assert_eq!(base64_decode("a"), Err(CodeToolError::InvalidBase64));
        assert_eq!(base64_decode("aGVsbG8=="), Err(CodeToolError::InvalidBase64));
        // "/w==" 解码为 0xFF，不是合法 UTF-8。
        assert_eq!(base64_decode("/w=="), Err(CodeToolError::InvalidUtf8));
        assert_eq!(
            CodeToolError::InvalidBase64.to_string(),
            "不是合法的 Base64"
        );
        assert_eq!(
            CodeToolError::InvalidBase64.message(Language::En),
            "Not valid Base64"
        );
    }

    // MARK: URL

    #[test]
    fn url_round_trips_and_keeps_unreserved() {
        assert_eq!(url_encode("AZaz09-_.~"), "AZaz09-_.~");
        assert_eq!(url_encode("a b&c=d/你好"), "a%20b%26c%3Dd%2F%E4%BD%A0%E5%A5%BD");
        assert_eq!(url_encode("+"), "%2B");
        let plain = "a b&c=d/你好?x=1#frag+plus";
        let encoded = url_encode(plain);
        assert_eq!(url_decode(&encoded).unwrap(), plain);
        assert_eq!(url_decode("a+b").unwrap(), "a+b");
        assert_eq!(url_decode("a%20b").unwrap(), "a b");
        assert_eq!(url_decode("%e4%bd%a0").unwrap(), "你");
        assert_eq!(url_decode("").unwrap(), "");
    }

    #[test]
    fn url_errors_are_specific() {
        assert_eq!(url_decode("%"), Err(CodeToolError::InvalidUrlEncoding));
        assert_eq!(url_decode("%2"), Err(CodeToolError::InvalidUrlEncoding));
        assert_eq!(url_decode("%ZZ"), Err(CodeToolError::InvalidUrlEncoding));
        assert_eq!(url_decode("100%"), Err(CodeToolError::InvalidUrlEncoding));
        assert_eq!(url_decode("%E4%BD"), Err(CodeToolError::InvalidUtf8));
        assert!(CodeToolError::InvalidUrlEncoding
            .to_string()
            .contains("URL 编码"));
    }

    // MARK: Hex

    #[test]
    fn hex_round_trips_text() {
        assert_eq!(hex_encode("Hi"), "4869");
        assert_eq!(hex_encode("你好"), "e4bda0e5a5bd");
        assert_eq!(hex_encode(""), "");
        for plain in ["Hi", "你好", "Luma 🚀", "\n\t"] {
            assert_eq!(hex_decode(&hex_encode(plain)).unwrap(), plain);
        }
    }

    #[test]
    fn hex_decode_tolerates_case_whitespace_and_prefix() {
        assert_eq!(hex_decode("48 69").unwrap(), "Hi");
        assert_eq!(hex_decode("4869\n").unwrap(), "Hi");
        assert_eq!(hex_decode("0x4869").unwrap(), "Hi");
        assert_eq!(hex_decode("0X4869").unwrap(), "Hi");
        assert_eq!(hex_decode("0x48 69").unwrap(), "Hi");
        assert_eq!(hex_decode("  ").unwrap(), "");
        assert_eq!(hex_decode("4869").unwrap(), "Hi");
    }

    #[test]
    fn hex_errors_are_specific() {
        assert_eq!(hex_decode("486"), Err(CodeToolError::InvalidHex));
        assert_eq!(hex_decode("4G"), Err(CodeToolError::InvalidHex));
        assert_eq!(hex_decode("0x"), Ok(String::new()));
        assert_eq!(hex_decode("zz"), Err(CodeToolError::InvalidHex));
        assert_eq!(hex_decode("ff"), Err(CodeToolError::InvalidUtf8));
        assert_eq!(hex_decode("e4bda0"), Ok("你".to_string()));
        assert!(CodeToolError::InvalidHex.to_string().contains("十六进制"));
    }

    // MARK: 哈希

    #[test]
    fn hashes_match_standard_vectors() {
        assert_eq!(
            sha256_hex("abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(md5_hex("abc"), "900150983cd24fb0d6963f7d28e17f72");
        assert_eq!(md5_hex(""), "d41d8cd98f00b204e9800998ecf8427e");
        assert_eq!(sha1_hex("abc"), "a9993e364706816aba3e25717850c26c9cd0d89d");
        assert_eq!(
            sha512_hex("abc"),
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"
        );
        // UTF-8 输入（不是按字符编码）。
        assert_eq!(
            sha256_hex("你好"),
            "670d9743542cae3ea7ebe36af56bd53648b0a1126162e78d81a32934a711302e"
        );
    }

    // MARK: UUID

    #[test]
    fn uuid_is_v4_and_unique() {
        let first = generate_uuid();
        let second = generate_uuid();
        assert_ne!(first, second);
        assert_eq!(first.len(), 36);
        assert_eq!(first.chars().filter(|ch| *ch == '-').count(), 4);
        let parsed = uuid::Uuid::parse_str(&first).unwrap();
        assert_eq!(parsed.get_version_num(), 4);
        assert_eq!(parsed.to_string(), first);
    }

    // MARK: 时间戳

    #[test]
    fn timestamp_to_datetime_accepts_seconds_and_milliseconds() {
        let seconds = timestamp_to_datetime("1714564800").unwrap();
        let millis = timestamp_to_datetime("1714564800000").unwrap();
        assert_eq!(seconds, millis);
        assert_eq!(timestamp_to_datetime(" 1714564800.75 ").unwrap(), seconds);
        assert_eq!(datetime_to_timestamp(&seconds).unwrap(), 1_714_564_800);
        // 输出是带时区的 RFC 3339（UTC 下为 Z，其余为 ±HH:MM）。
        assert!(seconds.contains('T'), "{seconds}");
        assert!(
            seconds.ends_with('Z') || seconds.contains('+') || seconds.rfind('-').unwrap() > 10,
            "{seconds}"
        );
        assert_eq!(datetime_to_timestamp(&timestamp_to_datetime("0").unwrap()).unwrap(), 0);
        assert_eq!(
            datetime_to_timestamp(&timestamp_to_datetime("1714564800").unwrap()).unwrap(),
            1_714_564_800
        );
    }

    #[test]
    fn datetime_to_timestamp_parses_rfc3339_with_zones() {
        assert_eq!(
            datetime_to_timestamp("2024-05-01T12:00:00Z").unwrap(),
            1_714_564_800
        );
        assert_eq!(
            datetime_to_timestamp("2024-05-01T20:00:00+08:00").unwrap(),
            1_714_564_800
        );
        assert_eq!(
            datetime_to_timestamp("2024-05-01T08:00:00-04:00").unwrap(),
            1_714_564_800
        );
        assert_eq!(
            datetime_to_timestamp("2024-05-01T12:00:00.250Z").unwrap(),
            1_714_564_800
        );
        assert_eq!(
            datetime_to_timestamp(" 2024-05-01T12:00:00Z ").unwrap(),
            1_714_564_800
        );
    }

    #[test]
    fn datetime_to_timestamp_parses_local_forms() {
        // 本地时间格式与本地零点应能互相换算，结果不依赖测试机所在时区。
        let local_date = NaiveDate::from_ymd_opt(2024, 5, 1).unwrap();
        let midnight = Local
            .from_local_datetime(&local_date.and_hms_opt(0, 0, 0).unwrap())
            .earliest()
            .unwrap()
            .timestamp();
        assert_eq!(datetime_to_timestamp("2024-05-01").unwrap(), midnight);
        assert_eq!(datetime_to_timestamp("2024/05/01").unwrap(), midnight);
        assert_eq!(
            datetime_to_timestamp("2024-05-01 09:30:15").unwrap(),
            midnight + 9 * 3600 + 30 * 60 + 15
        );
        assert_eq!(
            datetime_to_timestamp("2024-05-01T09:30:15").unwrap(),
            midnight + 9 * 3600 + 30 * 60 + 15
        );
        assert_eq!(
            datetime_to_timestamp("2024/05/01 09:30:15").unwrap(),
            midnight + 9 * 3600 + 30 * 60 + 15
        );
        assert_eq!(
            datetime_to_timestamp("2024-05-01 09:30").unwrap(),
            midnight + 9 * 3600 + 30 * 60
        );
    }

    #[test]
    fn timestamp_errors_are_specific() {
        for bad in ["", "abc", "12abc", "NaN", "inf", "1e300", "999999999999999999999"] {
            assert_eq!(
                timestamp_to_datetime(bad),
                Err(CodeToolError::InvalidTimestamp),
                "{bad:?}"
            );
        }
        for bad in [
            "",
            "yesterday",
            "2024-13-01",
            "2024-02-30",
            "2024-05-01 25:00:00",
            "2024-05-01T12:00:00+99:00",
            "05/01/2024",
        ] {
            assert_eq!(
                datetime_to_timestamp(bad),
                Err(CodeToolError::InvalidDate),
                "{bad:?}"
            );
        }
        assert_eq!(
            CodeToolError::InvalidTimestamp.to_string(),
            "请输入 Unix 时间戳（秒或毫秒）"
        );
        assert_eq!(
            CodeToolError::InvalidDate.message(Language::En),
            "Unrecognized date; try 2024-05-01 or 2024-05-01T12:00:00Z"
        );
    }

    #[test]
    fn timestamp_round_trips_known_instants() {
        for instant in [0i64, 946_684_800, 1_714_564_800, 2_000_000_000] {
            let text = timestamp_to_datetime(&instant.to_string()).unwrap();
            assert_eq!(datetime_to_timestamp(&text).unwrap(), instant, "{text}");
            if instant >= 100_000_000 {
                // 13 位毫秒值（≥ 1e11）才会被识别为毫秒；小数秒截断到秒。
                let millis = instant * 1000 + 999;
                assert_eq!(
                    datetime_to_timestamp(&timestamp_to_datetime(&millis.to_string()).unwrap())
                        .unwrap(),
                    instant
                );
            }
        }
    }
}
