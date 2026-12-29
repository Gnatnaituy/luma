//! Luma Canonical JSON v2（LCJ2）。
//!
//! 用于合并平局裁决与信封规范形（docs/sync-protocol-v2.md §8.3）：
//! - 紧凑 JSON，无任何非必要空白；
//! - 对象键按 Unicode 码点升序（Rust `str` 的 UTF-8 字节序与码点序一致）；
//! - 数组保持原顺序；
//! - 字符串仅转义 `"`、`\` 与 U+0000..U+001F（五个短转义，其余 `\u00xx` 小写），
//!   其余字符原样输出 UTF-8；
//! - 所有数字按 IEEE-754 binary64 规范化，并使用 ECMAScript `Number::toString`
//!   的最短往返格式（由 `ryu-js` 实现）；`-0` 归一为 `0`；非有限数输出 `null`
//!   （合法 JSON 中不会出现 NaN/Infinity）。
//!
//! 注意：这是 v2 冻结的精确规则。v1 的 Swift / Kotlin 实现对「同一设备同一毫秒
//! 双写」时的 payload 数字格式并不一致；v2 用本模块统一。

use serde_json::Value;

/// 把任意 JSON 值编码为 LCJ2 字符串。
pub fn canonical_json(value: &Value) -> String {
    let mut out = String::new();
    write_canonical(value, &mut out);
    out
}

/// 按 LCJ2 规则把 `f64` 格式化为 JSON 数字。
///
/// 非有限值（NaN / ±Infinity）不是合法 JSON 数字，返回 `"null"` 以保证零 panic。
pub fn canonical_number(value: f64) -> String {
    if !value.is_finite() {
        return "null".to_string();
    }
    if value == 0.0 {
        // 同时覆盖 +0.0 与 -0.0（ECMAScript 规范）。
        return "0".to_string();
    }
    let mut buffer = ryu_js::Buffer::new();
    buffer.format(value).to_string()
}

fn write_canonical(value: &Value, out: &mut String) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(true) => out.push_str("true"),
        Value::Bool(false) => out.push_str("false"),
        Value::Number(number) => {
            if let Some(float) = number.as_f64() {
                out.push_str(&canonical_number(float));
            } else {
                // serde_json 的 Number 总能转成 i64/u64/f64 之一；此分支仅为防御。
                out.push_str(&number.to_string());
            }
        }
        Value::String(text) => write_canonical_string(text, out),
        Value::Array(items) => {
            out.push('[');
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                write_canonical(item, out);
            }
            out.push(']');
        }
        Value::Object(map) => {
            let mut entries: Vec<(&String, &Value)> = map.iter().collect();
            entries.sort_by(|left, right| left.0.cmp(right.0));
            out.push('{');
            for (index, (key, item)) in entries.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                write_canonical_string(key, out);
                out.push(':');
                write_canonical(item, out);
            }
            out.push('}');
        }
    }
}

fn write_canonical_string(text: &str, out: &mut String) {
    out.push('"');
    for character in text.chars() {
        match character {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\u{08}' => out.push_str("\\b"),
            '\u{09}' => out.push_str("\\t"),
            '\u{0a}' => out.push_str("\\n"),
            '\u{0c}' => out.push_str("\\f"),
            '\u{0d}' => out.push_str("\\r"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn numbers_follow_ecmascript_formatting() {
        assert_eq!(canonical_number(0.0), "0");
        assert_eq!(canonical_number(-0.0), "0");
        assert_eq!(canonical_number(1.0), "1");
        assert_eq!(canonical_number(1.5), "1.5");
        assert_eq!(canonical_number(0.1), "0.1");
        assert_eq!(canonical_number(1500120000.0), "1500120000");
        assert_eq!(canonical_number(1e20), "100000000000000000000");
        assert_eq!(canonical_number(1e21), "1e+21");
        assert_eq!(canonical_number(1e-6), "0.000001");
        assert_eq!(canonical_number(1e-7), "1e-7");
        assert_eq!(canonical_number(f64::NAN), "null");
        assert_eq!(canonical_number(f64::INFINITY), "null");
    }

    #[test]
    fn objects_sort_by_code_point_and_compact() {
        let value = json!({"b": 1, "a": [true, null, "x"], "é": {"z": 2, "Z": 1}});
        assert_eq!(
            canonical_json(&value),
            r#"{"a":[true,null,"x"],"b":1,"é":{"Z":1,"z":2}}"#
        );
    }

    #[test]
    fn strings_escape_minimally() {
        let value = json!({"s": "a\"b\\c\n\t\r\u{0008}\u{000c}\u{0001}/é😀"});
        assert_eq!(
            canonical_json(&value),
            "{\"s\":\"a\\\"b\\\\c\\n\\t\\r\\b\\f\\u0001/é😀\"}"
        );
    }

    #[test]
    fn numbers_in_values_are_normalized() {
        let value = json!({"a": 1.0, "b": -0.0, "c": 1e2, "d": 1e21});
        assert_eq!(
            canonical_json(&value),
            r#"{"a":1,"b":0,"c":100,"d":1e+21}"#
        );
    }
}
