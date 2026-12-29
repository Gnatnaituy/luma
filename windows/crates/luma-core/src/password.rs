//! 安全随机密码生成。
//!
//! - 随机源：`getrandom`（Windows 上为系统 CSPRNG，即 `BCryptGenRandom`/`ProcessPrng`）；
//! - 无模偏差：每个字符下标都由 32 位随机数经**拒绝采样**得到（拒绝落在不完整区间里的值）；
//! - 每个启用的字符类至少出现一次（对整串做拒绝采样，保证结果在满足条件的串上均匀分布）；
//! - 默认排除易混淆字符 `0 O o 1 l I`（因此小写字母表也不含 `l` 与 `o`）。

use std::fmt;

use crate::settings::Language;

/// 密码长度上限，防止一次生成过长的字符串。
pub const PASSWORD_MAX_LENGTH: usize = 256;

/// 密码生成选项。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PasswordOptions {
    /// 密码长度。
    pub length: usize,
    /// 包含小写字母（a–z）。
    pub lowercase: bool,
    /// 包含大写字母（A–Z）。
    pub uppercase: bool,
    /// 包含数字（0–9）。
    pub digits: bool,
    /// 包含符号 `!@#$%^&*()-_=+`。
    pub symbols: bool,
    /// 排除易混淆字符 `0 O o 1 l I`（默认开启）。
    pub exclude_ambiguous: bool,
}

impl Default for PasswordOptions {
    fn default() -> Self {
        Self {
            length: 16,
            lowercase: true,
            uppercase: true,
            digits: true,
            symbols: true,
            exclude_ambiguous: true,
        }
    }
}

impl PasswordOptions {
    /// 指定长度，其余选项取默认值（四类字符全开、排除易混淆字符）。
    pub fn new(length: usize) -> Self {
        Self {
            length,
            ..Self::default()
        }
    }
}

/// 密码生成错误。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PasswordError {
    /// 一个小写字母、大写字母、数字、符号都没选。
    NoCharacterClasses,
    /// 长度太短：每个启用的字符类至少要出现一次，因此长度至少等于启用的字符类数量。
    LengthTooShort { minimum: usize },
    /// 长度超过 [`PASSWORD_MAX_LENGTH`]。
    LengthTooLong { maximum: usize },
    /// 系统随机源不可用。
    RandomSource(String),
}

impl PasswordError {
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (PasswordError::NoCharacterClasses, Language::Zh) => {
                "至少选择一种字符类型".to_string()
            }
            (PasswordError::NoCharacterClasses, Language::En) => {
                "Select at least one character type".to_string()
            }
            (PasswordError::LengthTooShort { minimum }, Language::Zh) => {
                format!("密码长度至少为 {minimum}（每种启用的字符至少出现一次）")
            }
            (PasswordError::LengthTooShort { minimum }, Language::En) => {
                format!("Password length must be at least {minimum} (one character from each enabled type)")
            }
            (PasswordError::LengthTooLong { maximum }, Language::Zh) => {
                format!("密码长度不能超过 {maximum}")
            }
            (PasswordError::LengthTooLong { maximum }, Language::En) => {
                format!("Password length must not exceed {maximum}")
            }
            (PasswordError::RandomSource(detail), Language::Zh) => {
                format!("系统安全随机源不可用：{detail}")
            }
            (PasswordError::RandomSource(detail), Language::En) => {
                format!("System random source is unavailable: {detail}")
            }
        }
    }
}

impl fmt::Display for PasswordError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for PasswordError {}

const LOWERCASE: &str = "abcdefghijklmnopqrstuvwxyz";
const LOWERCASE_UNAMBIGUOUS: &str = "abcdefghijkmnpqrstuvwxyz";
const UPPERCASE: &str = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
const UPPERCASE_UNAMBIGUOUS: &str = "ABCDEFGHJKLMNPQRSTUVWXYZ";
const DIGITS: &str = "0123456789";
const DIGITS_UNAMBIGUOUS: &str = "23456789";
const SYMBOLS: &str = "!@#$%^&*()-_=+";

/// 按选项返回启用的字符类集合（顺序固定：小写、大写、数字、符号）。
fn enabled_classes(options: &PasswordOptions) -> Vec<&'static str> {
    let mut classes = Vec::with_capacity(4);
    if options.lowercase {
        classes.push(if options.exclude_ambiguous {
            LOWERCASE_UNAMBIGUOUS
        } else {
            LOWERCASE
        });
    }
    if options.uppercase {
        classes.push(if options.exclude_ambiguous {
            UPPERCASE_UNAMBIGUOUS
        } else {
            UPPERCASE
        });
    }
    if options.digits {
        classes.push(if options.exclude_ambiguous {
            DIGITS_UNAMBIGUOUS
        } else {
            DIGITS
        });
    }
    if options.symbols {
        classes.push(SYMBOLS);
    }
    classes
}

/// 拒绝采样的一步：把 32 位随机值映射到 `[0, upper)`，落在偏斜区间的值返回 `None` 重试。
///
/// 令 `limit = floor(2^32 / upper) * upper`，只接受 `value < limit`；这样每个余数恰好对应
/// `limit / upper` 个原始值，结果严格均匀、无模偏差。
fn try_index(value: u32, upper: u32) -> Option<u32> {
    if upper == 0 {
        return None;
    }
    let range: u64 = 1 << 32;
    let upper64 = u64::from(upper);
    let limit = range - (range % upper64);
    if u64::from(value) < limit {
        Some((u64::from(value) % upper64) as u32)
    } else {
        None
    }
}

fn random_index(upper: usize) -> Result<usize, PasswordError> {
    if upper == 0 || upper > u32::MAX as usize {
        return Err(PasswordError::RandomSource("invalid range".to_string()));
    }
    let upper = upper as u32;
    loop {
        let mut bytes = [0u8; 4];
        getrandom::fill(&mut bytes)
            .map_err(|error| PasswordError::RandomSource(error.to_string()))?;
        if let Some(index) = try_index(u32::from_le_bytes(bytes), upper) {
            return Ok(index as usize);
        }
        // 否则重试（概率 < upper / 2^32，最多约 4 / 2^32）。
    }
}

/// 生成安全随机密码。成功返回的密码满足：
/// - 长度等于 `options.length`；
/// - 只包含启用的字符类，且每个启用的字符类至少出现一次；
/// - 启用 `exclude_ambiguous` 时不包含 `0 O o 1 l I`。
pub fn generate_password(options: &PasswordOptions) -> Result<String, PasswordError> {
    let classes = enabled_classes(options);
    if classes.is_empty() {
        return Err(PasswordError::NoCharacterClasses);
    }
    let minimum = classes.len();
    if options.length < minimum {
        return Err(PasswordError::LengthTooShort { minimum });
    }
    if options.length > PASSWORD_MAX_LENGTH {
        return Err(PasswordError::LengthTooLong {
            maximum: PASSWORD_MAX_LENGTH,
        });
    }

    let mut alphabet: Vec<char> = Vec::new();
    for class in &classes {
        alphabet.extend(class.chars());
    }
    if alphabet.is_empty() {
        return Err(PasswordError::NoCharacterClasses);
    }

    loop {
        let mut candidate = String::with_capacity(options.length);
        for _ in 0..options.length {
            let index = random_index(alphabet.len())?;
            candidate.push(alphabet[index]);
        }
        let covers_all = classes
            .iter()
            .all(|class| candidate.chars().any(|ch| class.contains(ch)));
        if covers_all {
            return Ok(candidate);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    fn all_chars() -> String {
        format!("{LOWERCASE}{UPPERCASE}{DIGITS}{SYMBOLS}")
    }

    #[test]
    fn default_options_are_sensible() {
        let options = PasswordOptions::default();
        assert_eq!(options.length, 16);
        assert!(options.lowercase && options.uppercase && options.digits && options.symbols);
        assert!(options.exclude_ambiguous);
        assert_eq!(PasswordOptions::new(24).length, 24);
    }

    #[test]
    fn default_password_has_requested_length_and_all_classes() {
        let options = PasswordOptions::default();
        for _ in 0..50 {
            let password = generate_password(&options).unwrap();
            assert_eq!(password.chars().count(), 16, "{password}");
            assert!(password.chars().any(|c| LOWERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| UPPERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| DIGITS_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| SYMBOLS.contains(c)));
            assert!(password.chars().all(|c| LOWERCASE_UNAMBIGUOUS.contains(c)
                || UPPERCASE_UNAMBIGUOUS.contains(c)
                || DIGITS_UNAMBIGUOUS.contains(c)
                || SYMBOLS.contains(c)));
            for ambiguous in ['0', 'O', 'o', '1', 'l', 'I'] {
                assert!(!password.contains(ambiguous), "{password} contains {ambiguous}");
            }
        }
    }

    #[test]
    fn ambiguous_characters_only_appear_when_enabled() {
        let options = PasswordOptions {
            length: 200,
            exclude_ambiguous: false,
            ..PasswordOptions::default()
        };
        let password = generate_password(&options).unwrap();
        assert_eq!(password.chars().count(), 200);
        assert!(password.chars().all(|c| all_chars().contains(c)));
        // 200 位里至少会出现一个易混淆字符，否则说明字母表不完整。
        assert!(password.chars().any(|c| "0Oo1lI".contains(c)));
        // 四类字符都必须出现。
        assert!(password.chars().any(|c| c.is_ascii_lowercase()));
        assert!(password.chars().any(|c| c.is_ascii_uppercase()));
        assert!(password.chars().any(|c| c.is_ascii_digit()));
        assert!(password.chars().any(|c| SYMBOLS.contains(c)));
    }

    #[test]
    fn each_class_can_be_selected_alone() {
        let digits = generate_password(&PasswordOptions {
            length: 12,
            lowercase: false,
            uppercase: false,
            digits: true,
            symbols: false,
            exclude_ambiguous: false,
        })
        .unwrap();
        assert_eq!(digits.len(), 12);
        assert!(digits.chars().all(|c| c.is_ascii_digit()));

        let symbols = generate_password(&PasswordOptions {
            length: 8,
            lowercase: false,
            uppercase: false,
            digits: false,
            symbols: true,
            exclude_ambiguous: true,
        })
        .unwrap();
        assert_eq!(symbols.len(), 8);
        assert!(symbols.chars().all(|c| SYMBOLS.contains(c)));
    }

    #[test]
    fn every_selected_class_appears_even_at_minimum_length() {
        for _ in 0..40 {
            let password = generate_password(&PasswordOptions::new(4)).unwrap();
            assert_eq!(password.chars().count(), 4);
            assert!(password.chars().any(|c| LOWERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| UPPERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| DIGITS_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| SYMBOLS.contains(c)));
        }
        // 三类 + 最小长度 3。
        let options = PasswordOptions {
            length: 3,
            lowercase: true,
            uppercase: true,
            digits: false,
            symbols: true,
            exclude_ambiguous: true,
        };
        for _ in 0..40 {
            let password = generate_password(&options).unwrap();
            assert_eq!(password.chars().count(), 3);
            assert!(password.chars().any(|c| LOWERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| UPPERCASE_UNAMBIGUOUS.contains(c)));
            assert!(password.chars().any(|c| SYMBOLS.contains(c)));
        }
    }

    #[test]
    fn generated_passwords_are_not_constant() {
        let options = PasswordOptions::default();
        let samples: HashSet<String> = (0..20).map(|_| generate_password(&options).unwrap()).collect();
        assert_eq!(samples.len(), 20, "generator should not repeat passwords");
    }

    #[test]
    fn validation_errors() {
        let none = PasswordOptions {
            lowercase: false,
            uppercase: false,
            digits: false,
            symbols: false,
            ..PasswordOptions::default()
        };
        assert_eq!(generate_password(&none), Err(PasswordError::NoCharacterClasses));

        assert_eq!(
            generate_password(&PasswordOptions::new(0)),
            Err(PasswordError::LengthTooShort { minimum: 4 })
        );
        assert_eq!(
            generate_password(&PasswordOptions::new(3)),
            Err(PasswordError::LengthTooShort { minimum: 4 })
        );
        let two_classes = PasswordOptions {
            length: 1,
            uppercase: false,
            symbols: false,
            ..PasswordOptions::default()
        };
        assert_eq!(
            generate_password(&two_classes),
            Err(PasswordError::LengthTooShort { minimum: 2 })
        );
        assert_eq!(
            generate_password(&PasswordOptions::new(PASSWORD_MAX_LENGTH + 1)),
            Err(PasswordError::LengthTooLong {
                maximum: PASSWORD_MAX_LENGTH
            })
        );
        assert!(generate_password(&PasswordOptions::new(PASSWORD_MAX_LENGTH)).is_ok());
    }

    #[test]
    fn rejection_sampling_has_no_modulo_bias() {
        // 2^32 % 3 == 1：4294967295 必须被拒绝，其余值被均匀映射到 0/1/2。
        assert_eq!(try_index(0, 3), Some(0));
        assert_eq!(try_index(1, 3), Some(1));
        assert_eq!(try_index(2, 3), Some(2));
        assert_eq!(try_index(4_294_967_294, 3), Some(2));
        assert_eq!(try_index(u32::MAX, 3), None);

        // 2^32 % 10 == 6：最后 6 个值 4294967290..=4294967295 必须被拒绝。
        assert_eq!(try_index(4_294_967_289, 10), Some(9));
        for value in 4_294_967_290..=u32::MAX {
            assert_eq!(try_index(value, 10), None, "{value} should be rejected");
        }
        // 合法区间内每个余数出现次数完全一致：count % upper == 0。
        let upper = 10u64;
        let limit = (1u64 << 32) - ((1u64 << 32) % upper);
        assert_eq!(limit % upper, 0);
        // 2 的幂：所有值都被接受，无拒绝。
        assert_eq!(try_index(u32::MAX, 64), Some(63));
        assert_eq!(try_index(123, 0), None);
    }

    #[test]
    fn error_messages_are_localized() {
        let error = PasswordError::LengthTooShort { minimum: 4 };
        assert!(error.to_string().contains("至少为 4"));
        assert!(error.message(Language::En).contains("at least 4"));
    }
}
