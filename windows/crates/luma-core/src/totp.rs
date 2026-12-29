//! 两步验证（TOTP）：Base32、RFC 4226 HOTP、RFC 6238 TOTP、otpauth:// 解析与账户元数据。
//!
//! 账户元数据（[`TwoFactorAccount`]）**不包含密钥**；密钥由调用方单独保存（Windows 上应进
//! DPAPI 密文存储），按账户 `id` 关联。本模块不落盘、不依赖 UI。

use std::collections::HashMap;
use std::fmt;

use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use sha2::{Sha256, Sha512};
use uuid::Uuid;

use crate::settings::Language;
use crate::util::now_unix_ms;

/// otpauth 密钥的最小字节数（80 位）：更短的密钥几乎都是输入错误。
pub const TOTP_MIN_SECRET_BYTES: usize = 10;
/// 验证码位数下限。
pub const TOTP_MIN_DIGITS: u32 = 4;
/// 验证码位数上限。
pub const TOTP_MAX_DIGITS: u32 = 10;
/// 刷新周期下限（秒）。
pub const TOTP_MIN_PERIOD: u32 = 1;
/// 刷新周期上限（秒）。
pub const TOTP_MAX_PERIOD: u32 = 600;

// MARK: - 错误

/// TOTP / otpauth 相关的统一错误；`message(language)` 提供中英文文案，`Display` 默认中文。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TotpError {
    /// 输入文本里没有 otpauth:// 链接。
    MissingLink,
    /// 遇到 Google Authenticator 的批量迁移链接。
    MigrationNotSupported,
    /// 链接是 HOTP（基于计数器）账户，当前只支持 TOTP。
    CounterBasedNotSupported,
    /// 链接缺少 secret 参数。
    MissingSecret,
    /// secret 不是合法的 Base32，或为空。
    InvalidSecret,
    /// secret 解码后的字节数不足 [`TOTP_MIN_SECRET_BYTES`]。
    SecretTooShort { minimum_bytes: usize },
    /// digits 不在 [`TOTP_MIN_DIGITS`]..=[`TOTP_MAX_DIGITS`] 内。
    InvalidDigits,
    /// period 不在 [`TOTP_MIN_PERIOD`]..=[`TOTP_MAX_PERIOD`] 内。
    InvalidPeriod,
    /// 发行方与账户名都为空。
    MissingLabel,
}

impl TotpError {
    /// 本地化错误文案。
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (TotpError::MissingLink, Language::Zh) => "没有识别到 otpauth:// 链接".to_string(),
            (TotpError::MissingLink, Language::En) => "No otpauth:// link was found".to_string(),
            (TotpError::MigrationNotSupported, Language::Zh) => {
                "这是 Google Authenticator 迁移二维码，暂不支持，请在原应用中逐个查看密钥".to_string()
            }
            (TotpError::MigrationNotSupported, Language::En) => {
                "This is a Google Authenticator migration code, which is not supported yet. Read each secret in the original app instead"
                    .to_string()
            }
            (TotpError::CounterBasedNotSupported, Language::Zh) => {
                "暂不支持基于计数器的 HOTP 账户".to_string()
            }
            (TotpError::CounterBasedNotSupported, Language::En) => {
                "Counter-based HOTP accounts are not supported yet".to_string()
            }
            (TotpError::MissingSecret, Language::Zh) => "链接缺少 secret 参数".to_string(),
            (TotpError::MissingSecret, Language::En) => {
                "The link has no secret parameter".to_string()
            }
            (TotpError::InvalidSecret, Language::Zh) => "密钥不是合法的 Base32 字符串".to_string(),
            (TotpError::InvalidSecret, Language::En) => "The secret is not valid Base32".to_string(),
            (TotpError::SecretTooShort { .. }, Language::Zh) => {
                "密钥太短，请检查是否复制完整".to_string()
            }
            (TotpError::SecretTooShort { .. }, Language::En) => {
                "The secret is too short. Check that it was copied completely".to_string()
            }
            (TotpError::InvalidDigits, Language::Zh) => {
                "验证码位数需要在 4 到 10 之间".to_string()
            }
            (TotpError::InvalidDigits, Language::En) => {
                "Code length must be between 4 and 10 digits".to_string()
            }
            (TotpError::InvalidPeriod, Language::Zh) => {
                "刷新周期需要在 1 到 600 秒之间".to_string()
            }
            (TotpError::InvalidPeriod, Language::En) => {
                "The refresh period must be between 1 and 600 seconds".to_string()
            }
            (TotpError::MissingLabel, Language::Zh) => "请填写发行方或账户名".to_string(),
            (TotpError::MissingLabel, Language::En) => "Enter an issuer or account name".to_string(),
        }
    }
}

impl fmt::Display for TotpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for TotpError {}

/// Base32 解码错误。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Base32Error {
    /// 去掉分隔符后为空，或没有解码出任何完整字节。
    Empty,
    /// 含有 Base32 字母表（A–Z、2–7）之外的字符。
    InvalidCharacter(char),
}

impl Base32Error {
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (Base32Error::Empty, Language::Zh) => "密钥不是合法的 Base32 字符串".to_string(),
            (Base32Error::Empty, Language::En) => "The secret is not valid Base32".to_string(),
            (Base32Error::InvalidCharacter(ch), Language::Zh) => {
                format!("密钥含有 Base32 字母表之外的字符：{ch}")
            }
            (Base32Error::InvalidCharacter(ch), Language::En) => {
                format!("The secret contains a character outside the Base32 alphabet: {ch}")
            }
        }
    }
}

impl fmt::Display for Base32Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for Base32Error {}

// MARK: - Base32（RFC 4648）

const BASE32_ALPHABET: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

/// 归一化 Base32 密钥：转大写并去掉空白、连字符与 `=` 填充（与 Mac/Android 端保存格式一致）。
pub fn base32_normalize(input: &str) -> String {
    input
        .chars()
        .filter(|ch| !ch.is_whitespace() && *ch != '-' && *ch != '=')
        .map(|ch| ch.to_ascii_uppercase())
        .collect()
}

/// Base32 编码（RFC 4648 标准字母表，带 `=` 填充到 8 的倍数）。
pub fn base32_encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(5) * 8);
    let mut buffer: u32 = 0;
    let mut bits: u32 = 0;
    for byte in bytes {
        buffer = (buffer << 8) | u32::from(*byte);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(BASE32_ALPHABET[((buffer >> bits) & 0x1f) as usize] as char);
        }
        buffer &= (1 << bits) - 1;
    }
    if bits > 0 {
        out.push(BASE32_ALPHABET[((buffer << (5 - bits)) & 0x1f) as usize] as char);
    }
    while out.len() % 8 != 0 {
        out.push('=');
    }
    out
}

/// Base32 解码（RFC 4648）。容忍小写、空白、连字符与 `=` 填充；遇到字母表外字符返回错误。
/// 输入为空或没有解码出任何字节时返回 [`Base32Error::Empty`]。
pub fn base32_decode(input: &str) -> Result<Vec<u8>, Base32Error> {
    let normalized = base32_normalize(input);
    if normalized.is_empty() {
        return Err(Base32Error::Empty);
    }
    let mut buffer: u32 = 0;
    let mut bits: u32 = 0;
    let mut out = Vec::with_capacity(normalized.len() * 5 / 8);
    for ch in normalized.chars() {
        let value = match ch {
            'A'..='Z' => ch as u8 - b'A',
            '2'..='7' => ch as u8 - b'2' + 26,
            other => return Err(Base32Error::InvalidCharacter(other)),
        };
        buffer = (buffer << 5) | u32::from(value);
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push(((buffer >> bits) & 0xff) as u8);
            buffer &= (1 << bits) - 1;
        }
    }
    if out.is_empty() {
        return Err(Base32Error::Empty);
    }
    Ok(out)
}

// MARK: - 算法

/// HMAC 哈希算法。JSON / 协议取值：`sha1` / `sha256` / `sha512`；默认 SHA-1。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum TotpAlgorithm {
    #[default]
    Sha1,
    Sha256,
    Sha512,
}

impl TotpAlgorithm {
    pub const ALL: [TotpAlgorithm; 3] = [
        TotpAlgorithm::Sha1,
        TotpAlgorithm::Sha256,
        TotpAlgorithm::Sha512,
    ];

    /// 展示名：`SHA1` / `SHA256` / `SHA512`。
    pub fn title(self) -> &'static str {
        match self {
            TotpAlgorithm::Sha1 => "SHA1",
            TotpAlgorithm::Sha256 => "SHA256",
            TotpAlgorithm::Sha512 => "SHA512",
        }
    }

    /// 从 otpauth 的 `algorithm` 参数解析（容忍 `SHA-1`、`sha_256` 等写法）；
    /// 未知或空值按规范回落到 SHA-1。
    pub fn from_name(raw: &str) -> Self {
        let normalized: String = raw
            .chars()
            .filter(|ch| *ch != '-' && *ch != '_' && !ch.is_whitespace())
            .map(|ch| ch.to_ascii_lowercase())
            .collect();
        match normalized.as_str() {
            "sha256" => TotpAlgorithm::Sha256,
            "sha512" => TotpAlgorithm::Sha512,
            _ => TotpAlgorithm::Sha1,
        }
    }
}

/// 校验验证码位数与刷新周期；不合法时返回 [`TotpError::InvalidDigits`] / [`TotpError::InvalidPeriod`]。
pub fn validate_totp_params(digits: u32, period: u32) -> Result<(), TotpError> {
    if !(TOTP_MIN_DIGITS..=TOTP_MAX_DIGITS).contains(&digits) {
        return Err(TotpError::InvalidDigits);
    }
    if !(TOTP_MIN_PERIOD..=TOTP_MAX_PERIOD).contains(&period) {
        return Err(TotpError::InvalidPeriod);
    }
    Ok(())
}

// MARK: - HOTP / TOTP

fn hmac_sha1(secret: &[u8], message: &[u8]) -> Result<Vec<u8>, TotpError> {
    let mut mac = <Hmac<Sha1> as Mac>::new_from_slice(secret).map_err(|_| TotpError::InvalidSecret)?;
    mac.update(message);
    Ok(mac.finalize().into_bytes().to_vec())
}

fn hmac_sha256(secret: &[u8], message: &[u8]) -> Result<Vec<u8>, TotpError> {
    let mut mac =
        <Hmac<Sha256> as Mac>::new_from_slice(secret).map_err(|_| TotpError::InvalidSecret)?;
    mac.update(message);
    Ok(mac.finalize().into_bytes().to_vec())
}

fn hmac_sha512(secret: &[u8], message: &[u8]) -> Result<Vec<u8>, TotpError> {
    let mut mac =
        <Hmac<Sha512> as Mac>::new_from_slice(secret).map_err(|_| TotpError::InvalidSecret)?;
    mac.update(message);
    Ok(mac.finalize().into_bytes().to_vec())
}

fn hmac_digest(
    secret: &[u8],
    message: &[u8],
    algorithm: TotpAlgorithm,
) -> Result<Vec<u8>, TotpError> {
    match algorithm {
        TotpAlgorithm::Sha1 => hmac_sha1(secret, message),
        TotpAlgorithm::Sha256 => hmac_sha256(secret, message),
        TotpAlgorithm::Sha512 => hmac_sha512(secret, message),
    }
}

/// RFC 4226 HOTP：`secret` 为解码后的密钥字节，`counter` 为 8 字节大端计数器的值。
///
/// 动态截断（offset / 0x7F / 10^digits）；`digits` 必须在 4..=10 内。
pub fn hotp(
    secret: &[u8],
    counter: u64,
    algorithm: TotpAlgorithm,
    digits: u32,
) -> Result<String, TotpError> {
    if secret.is_empty() {
        return Err(TotpError::InvalidSecret);
    }
    if !(TOTP_MIN_DIGITS..=TOTP_MAX_DIGITS).contains(&digits) {
        return Err(TotpError::InvalidDigits);
    }
    let digest = hmac_digest(secret, &counter.to_be_bytes(), algorithm)?;
    let length = digest.len();
    let offset = usize::from(digest[length - 1] & 0x0f);
    let slice = digest
        .get(offset..offset + 4)
        .ok_or(TotpError::InvalidSecret)?;
    let binary = ((u32::from(slice[0]) & 0x7f) << 24)
        | (u32::from(slice[1]) << 16)
        | (u32::from(slice[2]) << 8)
        | u32::from(slice[3]);
    let modulus = 10u64.pow(digits);
    let value = u64::from(binary) % modulus;
    Ok(format!("{value:0width$}", width = digits as usize))
}

/// 当前时间所在的 TOTP 周期序号（`floor(unix_time / period)`）。
pub fn totp_counter(unix_time: u64, period: u32) -> u64 {
    unix_time / u64::from(period.max(1))
}

/// 当前周期还剩多少秒（周期起点返回完整周期长度）。
pub fn totp_remaining_seconds(period: u32, unix_time: u64) -> u32 {
    let length = u64::from(period.max(1));
    (length - (unix_time % length)) as u32
}

/// 当前周期已经走过的比例（0.0 为刚刷新，趋近 1.0 为即将刷新）。
pub fn totp_progress(period: u32, unix_time: u64) -> f64 {
    let length = u64::from(period.max(1));
    (length - u64::from(totp_remaining_seconds(period, unix_time))) as f64 / length as f64
}

/// RFC 6238 TOTP：`secret` 为解码后的密钥字节，`unix_time` 为 Unix 秒。
pub fn generate_totp(
    secret: &[u8],
    algorithm: TotpAlgorithm,
    digits: u32,
    period: u32,
    unix_time: u64,
) -> Result<String, TotpError> {
    validate_totp_params(digits, period)?;
    if secret.is_empty() {
        return Err(TotpError::InvalidSecret);
    }
    hotp(
        secret,
        totp_counter(unix_time, period),
        algorithm,
        digits,
    )
}

/// 以 Base32 字符串形式提供密钥的 TOTP 生成。密钥非法或为空返回 [`TotpError::InvalidSecret`]。
pub fn generate_totp_base32(
    secret_base32: &str,
    algorithm: TotpAlgorithm,
    digits: u32,
    period: u32,
    unix_time: u64,
) -> Result<String, TotpError> {
    let secret = base32_decode(secret_base32).map_err(|_| TotpError::InvalidSecret)?;
    generate_totp(&secret, algorithm, digits, period, unix_time)
}

/// 为账户元数据 + 单独保存的 Base32 密钥生成验证码（使用账户的算法/位数/周期）。
pub fn generate_totp_for_account(
    account: &TwoFactorAccount,
    secret_base32: &str,
    unix_time: u64,
) -> Result<String, TotpError> {
    generate_totp_base32(
        secret_base32,
        account.algorithm,
        account.digits,
        account.period,
        unix_time,
    )
}

/// 六位验证码按 `123 456` 分组，八位按 `1234 5678` 分组，便于核对；四位及以下原样返回。
pub fn group_code(code: &str) -> String {
    let characters: Vec<char> = code.chars().collect();
    if characters.len() <= 4 {
        return code.to_string();
    }
    let middle = characters.len() / 2;
    let left: String = characters[..middle].iter().collect();
    let right: String = characters[middle..].iter().collect();
    format!("{left} {right}")
}

/// 隐藏状态下的占位符：保留分组空格，宽度与真实验证码一致（数字替换为 `•`）。
pub fn mask_code(code: &str) -> String {
    group_code(code)
        .chars()
        .map(|ch| if ch.is_ascii_digit() { '•' } else { ch })
        .collect()
}

/// 按显示模式输出验证码：隐藏时用 [`mask_code`]，否则用 [`group_code`]。
pub fn display_code(code: &str, hidden: bool) -> String {
    if hidden {
        mask_code(code)
    } else {
        group_code(code)
    }
}

// MARK: - 账户

fn default_digits() -> u32 {
    6
}

fn default_period() -> u32 {
    30
}

/// 两步验证账户元数据（**不含密钥**）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TwoFactorAccount {
    pub id: Uuid,
    #[serde(default)]
    pub issuer: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub algorithm: TotpAlgorithm,
    #[serde(default = "default_digits")]
    pub digits: u32,
    #[serde(default = "default_period")]
    pub period: u32,
    /// 创建时间（Unix 毫秒）。
    #[serde(default)]
    pub created_at_ms: i64,
}

impl TwoFactorAccount {
    /// 新建账户（生成随机 UUID，创建时间为当前时间）；会校验位数、周期与标题非空。
    pub fn new(
        issuer: impl Into<String>,
        name: impl Into<String>,
        algorithm: TotpAlgorithm,
        digits: u32,
        period: u32,
    ) -> Result<Self, TotpError> {
        let draft = OtpAuthDraft {
            issuer: issuer.into(),
            name: name.into(),
            // 账户元数据不持有密钥；构造时先占位，随后直接校验标题与参数。
            secret: String::new(),
            algorithm,
            digits,
            period,
        };
        let (issuer, name) = normalized_label(&draft.issuer, &draft.name)?;
        validate_totp_params(digits, period)?;
        Ok(Self {
            id: Uuid::new_v4(),
            issuer,
            name,
            algorithm,
            digits,
            period,
            created_at_ms: now_unix_ms(),
        })
    }

    /// 由已解析/验证过的草稿生成账户（新 UUID、当前时间）。
    pub fn from_draft(draft: &OtpAuthDraft) -> Result<Self, TotpError> {
        draft.to_account()
    }

    /// 由草稿生成账户，并指定 `id` 与创建时间（导入、同步或测试时使用）。
    pub fn from_draft_at(
        draft: &OtpAuthDraft,
        id: Uuid,
        created_at_ms: i64,
    ) -> Result<Self, TotpError> {
        draft.to_account_at(id, created_at_ms)
    }

    /// 校验元数据：标题非空、位数与周期在允许范围内。
    pub fn validate(&self) -> Result<(), TotpError> {
        let _ = normalized_label(&self.issuer, &self.name)?;
        validate_totp_params(self.digits, self.period)
    }

    /// 列表主标题：优先发行方，没有发行方时退回账户名。
    pub fn title(&self) -> &str {
        let issuer = self.issuer.trim();
        if issuer.is_empty() {
            self.name.trim()
        } else {
            issuer
        }
    }

    /// 副标题：发行方为空或与账户名相同时不重复展示（返回空串）。
    pub fn subtitle(&self) -> &str {
        let issuer = self.issuer.trim();
        let name = self.name.trim();
        if issuer.is_empty() || issuer == name {
            ""
        } else {
            name
        }
    }

    /// 详情文案，例如 `SHA1 · 6 位 · 30 秒` / `SHA1 · 6 digits · 30s`。
    pub fn detail(&self, language: Language) -> String {
        match language {
            Language::Zh => format!(
                "{} · {} 位 · {} 秒",
                self.algorithm.title(),
                self.digits,
                self.period
            ),
            Language::En => format!(
                "{} · {} digits · {}s",
                self.algorithm.title(),
                self.digits,
                self.period
            ),
        }
    }

    /// 头像占位字母：标题首字符的大写形式。
    pub fn initial(&self) -> String {
        self.title()
            .chars()
            .next()
            .map(|ch| ch.to_uppercase().collect())
            .unwrap_or_default()
    }

    /// 本地过滤匹配（不区分大小写）：发行方、账户名、详情文案或算法名包含查询词。
    /// 空查询返回 `false`。
    pub fn matches(&self, query: &str) -> bool {
        let query = query.trim().to_lowercase();
        if query.is_empty() {
            return false;
        }
        let haystack = format!(
            "{} {} {} {} {}",
            self.issuer,
            self.name,
            self.detail(Language::Zh),
            self.detail(Language::En),
            self.algorithm.title()
        )
        .to_lowercase();
        haystack.contains(&query)
    }

    /// 便捷方法：用账户参数与单独保存的 Base32 密钥生成验证码（等价于 [`generate_totp_for_account`]）。
    pub fn code(&self, secret_base32: &str, unix_time: u64) -> Result<String, TotpError> {
        generate_totp_for_account(self, secret_base32, unix_time)
    }
}

fn normalized_label(issuer: &str, name: &str) -> Result<(String, String), TotpError> {
    let issuer = issuer.trim().to_string();
    let mut name = name.trim().to_string();
    if issuer.is_empty() && name.is_empty() {
        return Err(TotpError::MissingLabel);
    }
    if name.is_empty() {
        name = issuer.clone();
    }
    Ok((issuer, name))
}

// MARK: - otpauth 草稿与解析

/// 待入库的账户草稿：包含密钥（Base32），由手动录入或 otpauth:// 链接解析得到。
/// 持久化账户前请用 [`OtpAuthDraft::to_account`] 生成不含密钥的 [`TwoFactorAccount`]，
/// 密钥另行保存。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OtpAuthDraft {
    pub issuer: String,
    pub name: String,
    pub secret: String,
    pub algorithm: TotpAlgorithm,
    pub digits: u32,
    pub period: u32,
}

impl OtpAuthDraft {
    /// 手动录入的便捷构造：默认 SHA1 / 6 位 / 30 秒；字段为 `pub`，可直接修改或结构体字面量构造。
    pub fn new(
        issuer: impl Into<String>,
        name: impl Into<String>,
        secret: impl Into<String>,
    ) -> Self {
        Self {
            issuer: issuer.into(),
            name: name.into(),
            secret: secret.into(),
            algorithm: TotpAlgorithm::Sha1,
            digits: 6,
            period: 30,
        }
    }

    /// 列表主标题（未校验时也可用于预览）：发行方优先，否则账户名。
    pub fn display_title(&self) -> &str {
        let issuer = self.issuer.trim();
        if issuer.is_empty() {
            self.name.trim()
        } else {
            issuer
        }
    }

    /// 校验并归一化：去掉标题首尾空白、空账户名回退为发行方、Base32 密钥转成规范大写，
    /// 校验密钥长度（≥ 10 字节）与位数/周期范围。
    pub fn validated(&self) -> Result<OtpAuthDraft, TotpError> {
        let (issuer, name) = normalized_label(&self.issuer, &self.name)?;
        let secret_bytes = base32_decode(&self.secret).map_err(|_| TotpError::InvalidSecret)?;
        if secret_bytes.len() < TOTP_MIN_SECRET_BYTES {
            return Err(TotpError::SecretTooShort {
                minimum_bytes: TOTP_MIN_SECRET_BYTES,
            });
        }
        validate_totp_params(self.digits, self.period)?;
        Ok(OtpAuthDraft {
            issuer,
            name,
            secret: base32_normalize(&self.secret),
            algorithm: self.algorithm,
            digits: self.digits,
            period: self.period,
        })
    }

    /// 校验后生成账户元数据（新 UUID、当前时间）。密钥不会进入账户。
    pub fn to_account(&self) -> Result<TwoFactorAccount, TotpError> {
        self.to_account_at(Uuid::new_v4(), now_unix_ms())
    }

    /// 校验后生成账户元数据，并指定 `id` 与创建时间（Unix 毫秒）。
    pub fn to_account_at(&self, id: Uuid, created_at_ms: i64) -> Result<TwoFactorAccount, TotpError> {
        let draft = self.validated()?;
        Ok(TwoFactorAccount {
            id,
            issuer: draft.issuer,
            name: draft.name,
            algorithm: draft.algorithm,
            digits: draft.digits,
            period: draft.period,
            created_at_ms,
        })
    }
}

/// 从任意文本（粘贴内容、二维码载荷、明文导出文件）中找出第一条合法的 otpauth 链接。
/// 以空白为链接边界；忽略大小写。
pub fn first_otpauth_link(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    let mut index = 0usize;
    while index + 7 <= bytes.len() {
        let matches_keyword = text.is_char_boundary(index)
            && bytes[index..index + 7].eq_ignore_ascii_case(b"otpauth");
        if matches_keyword {
            let rest = &text[index..];
            let end = rest
                .char_indices()
                .find(|(_, ch)| ch.is_whitespace())
                .map(|(offset, _)| offset)
                .unwrap_or(rest.len());
            let token = &rest[..end];
            let lower = token.to_ascii_lowercase();
            if lower.starts_with("otpauth://") || lower.starts_with("otpauth-migration://") {
                return Some(token.to_string());
            }
            index += end.max(1);
        } else {
            index += 1;
        }
    }
    None
}

fn hex_digit(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

/// 百分号解码；`+` 不在这里处理。格式错误或结果不是 UTF-8 时返回 `None`。
fn percent_decode(text: &str) -> Option<String> {
    if !text.contains('%') {
        return Some(text.to_string());
    }
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut index = 0usize;
    while index < bytes.len() {
        if bytes[index] == b'%' {
            if index + 2 >= bytes.len() {
                return None;
            }
            let high = hex_digit(bytes[index + 1])?;
            let low = hex_digit(bytes[index + 2])?;
            out.push((high << 4) | low);
            index += 3;
        } else {
            out.push(bytes[index]);
            index += 1;
        }
    }
    String::from_utf8(out).ok()
}

/// URL 组件解码：`+` 视作空格后做百分号解码；解码失败时原样返回。
fn decode_component(text: &str) -> String {
    let plus_to_space = text.replace('+', " ");
    percent_decode(&plus_to_space).unwrap_or_else(|| text.to_string())
}

/// 解析 query：`+` 视作空格、百分号解码、键名统一小写、重复键取第一个。
fn parse_query(query: &str) -> HashMap<String, String> {
    let mut parameters: HashMap<String, String> = HashMap::new();
    for pair in query.split('&').filter(|pair| !pair.is_empty()) {
        let (raw_key, raw_value) = pair.split_once('=').unwrap_or((pair, ""));
        let key = decode_component(raw_key).to_ascii_lowercase();
        let value = decode_component(raw_value);
        parameters.entry(key).or_insert(value);
    }
    parameters
}

/// 解析一条 otpauth:// 链接（或含链接的整段文字）为已校验的账户草稿：
///
/// - 从文本中抓取第一条合法链接；`otpauth-migration://` 明确报错；
/// - 只支持 `totp`（`hotp` 明确报错）；
/// - label 按第一个冒号拆成 issuer / name，query 里的 issuer 优先；
/// - `digits` 默认 6、`period` 默认 30、未知 `algorithm` 回落 SHA-1；
/// - 密钥归一化为大写 Base32，要求解码后至少 10 字节；位数 4–10、周期 1–600；标题非空。
pub fn parse_otpauth(input: &str) -> Result<OtpAuthDraft, TotpError> {
    let link = first_otpauth_link(input).ok_or(TotpError::MissingLink)?;
    let lower = link.to_ascii_lowercase();
    if lower.starts_with("otpauth-migration://") {
        return Err(TotpError::MigrationNotSupported);
    }
    const SCHEME: &str = "otpauth://";
    if !lower.starts_with(SCHEME) {
        return Err(TotpError::MissingLink);
    }
    // 链接以 ASCII 前缀开头，按字节长度截取是安全的。
    let body = &link[SCHEME.len()..];
    let (label_path, query) = body.split_once('?').unwrap_or((body, ""));
    let (kind_raw, label_raw) = label_path.split_once('/').unwrap_or((label_path, ""));
    let kind = kind_raw.to_ascii_lowercase();
    if kind == "hotp" {
        return Err(TotpError::CounterBasedNotSupported);
    }
    if kind != "totp" {
        return Err(TotpError::MissingLink);
    }

    let label = decode_component(label_raw);
    let parameters = parse_query(query);

    let raw_secret = parameters.get("secret").map(String::as_str).unwrap_or("");
    if raw_secret.is_empty() {
        return Err(TotpError::MissingSecret);
    }

    let digits = match parameters.get("digits").filter(|value| !value.is_empty()) {
        Some(raw) => raw.parse::<u32>().map_err(|_| TotpError::InvalidDigits)?,
        None => 6,
    };
    let period = match parameters.get("period").filter(|value| !value.is_empty()) {
        Some(raw) => raw.parse::<u32>().map_err(|_| TotpError::InvalidPeriod)?,
        None => 30,
    };
    let algorithm = TotpAlgorithm::from_name(
        parameters
            .get("algorithm")
            .map(String::as_str)
            .unwrap_or(""),
    );

    let (label_issuer, label_name) = match label.split_once(':') {
        Some((issuer, name)) => (issuer.trim().to_string(), name.trim().to_string()),
        None => (String::new(), label.trim().to_string()),
    };
    let query_issuer = parameters
        .get("issuer")
        .map(|issuer| issuer.trim().to_string())
        .unwrap_or_default();
    let issuer = if query_issuer.is_empty() {
        label_issuer
    } else {
        query_issuer
    };

    OtpAuthDraft {
        issuer,
        name: label_name,
        secret: raw_secret.to_string(),
        algorithm,
        digits,
        period,
    }
    .validated()
}

#[cfg(test)]
mod tests {
    use super::*;

    const RFC_SHA1_SECRET: &[u8] = b"12345678901234567890";
    const RFC_SHA256_SECRET: &[u8] = b"12345678901234567890123456789012";
    const RFC_SHA512_SECRET: &[u8] =
        b"1234567890123456789012345678901234567890123456789012345678901234";

    // MARK: Base32

    #[test]
    fn base32_matches_rfc4648_vectors() {
        let cases = [
            ("", ""),
            ("f", "MY======"),
            ("fo", "MZXQ===="),
            ("foo", "MZXW6==="),
            ("foob", "MZXW6YQ="),
            ("fooba", "MZXW6YTB"),
            ("foobar", "MZXW6YTBOI======"),
        ];
        for (plain, encoded) in cases {
            assert_eq!(base32_encode(plain.as_bytes()), encoded, "encode {plain:?}");
            if plain.is_empty() {
                assert_eq!(base32_decode(encoded), Err(Base32Error::Empty));
            } else {
                assert_eq!(base32_decode(encoded).unwrap(), plain.as_bytes(), "decode {encoded}");
            }
        }
        assert_eq!(base32_decode("MZXW6YTBOI======").unwrap(), b"foobar");
    }

    #[test]
    fn base32_normalizes_and_tolerates_separators() {
        assert_eq!(base32_normalize("  jbsw-y3dp ehpk3pxp =="), "JBSWY3DPEHPK3PXP");
        for variant in [
            "JBSWY3DPEHPK3PXP",
            "jbswy3dpehpk3pxp",
            "JBSW Y3DP EHPK 3PXP",
            "JBSW-Y3DP-EHPK-3PXP",
            "JBSWY3DPEHPK3PXP======",
        ] {
            assert_eq!(
                base32_decode(variant).unwrap(),
                base32_decode("JBSWY3DPEHPK3PXP").unwrap(),
                "{variant}"
            );
        }
        assert_eq!(base32_decode("JBSWY3DPEHPK3PXP").unwrap().len(), 10);
    }

    #[test]
    fn base32_rejects_invalid_input() {
        assert_eq!(base32_decode(""), Err(Base32Error::Empty));
        assert_eq!(base32_decode("   --== "), Err(Base32Error::Empty));
        assert_eq!(base32_decode("A"), Err(Base32Error::Empty));
        assert_eq!(base32_decode("MZXW6YT1"), Err(Base32Error::InvalidCharacter('1')));
        assert_eq!(base32_decode("MZXW8"), Err(Base32Error::InvalidCharacter('8')));
        assert_eq!(base32_decode("abc!"), Err(Base32Error::InvalidCharacter('!')));
        assert_eq!(base32_decode("密钥"), Err(Base32Error::InvalidCharacter('密')));
        assert!(Base32Error::InvalidCharacter('1')
            .to_string()
            .contains("Base32"));
    }

    #[test]
    fn base32_round_trips_arbitrary_bytes() {
        for length in 0..40 {
            let bytes: Vec<u8> = (0..length).map(|index| (index * 37 + 11) as u8).collect();
            let encoded = base32_encode(&bytes);
            assert_eq!(encoded.len() % 8, 0);
            if bytes.is_empty() {
                assert_eq!(base32_decode(&encoded), Err(Base32Error::Empty));
            } else {
                assert_eq!(base32_decode(&encoded).unwrap(), bytes, "length {length}");
            }
        }
    }

    // MARK: RFC 4226 HOTP

    #[test]
    fn hotp_matches_rfc4226_vectors() {
        let expected = [
            "755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583",
            "399871", "520489",
        ];
        for (counter, code) in expected.iter().enumerate() {
            let actual =
                hotp(RFC_SHA1_SECRET, counter as u64, TotpAlgorithm::Sha1, 6).unwrap();
            assert_eq!(&actual, code, "counter {counter}");
        }
    }

    // MARK: RFC 6238 TOTP

    #[test]
    fn totp_matches_rfc6238_sha1_vectors() {
        let vectors = [
            (59u64, "94287082"),
            (1_111_111_109, "07081804"),
            (1_111_111_111, "14050471"),
            (1_234_567_890, "89005924"),
            (2_000_000_000, "69279037"),
            (20_000_000_000, "65353130"),
        ];
        for (time, expected) in vectors {
            let actual = generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 8, 30, time).unwrap();
            assert_eq!(actual, expected, "t={time}");
        }
    }

    #[test]
    fn totp_matches_rfc6238_sha256_vectors() {
        let vectors = [
            (59u64, "46119246"),
            (1_111_111_109, "68084774"),
            (1_111_111_111, "67062674"),
            (1_234_567_890, "91819424"),
            (2_000_000_000, "90698825"),
            (20_000_000_000, "77737706"),
        ];
        for (time, expected) in vectors {
            let actual =
                generate_totp(RFC_SHA256_SECRET, TotpAlgorithm::Sha256, 8, 30, time).unwrap();
            assert_eq!(actual, expected, "t={time}");
        }
    }

    #[test]
    fn totp_matches_rfc6238_sha512_vectors() {
        let vectors = [
            (59u64, "90693936"),
            (1_111_111_109, "25091201"),
            (1_111_111_111, "99943326"),
            (1_234_567_890, "93441116"),
            (2_000_000_000, "38618901"),
            (20_000_000_000, "47863826"),
        ];
        for (time, expected) in vectors {
            let actual =
                generate_totp(RFC_SHA512_SECRET, TotpAlgorithm::Sha512, 8, 30, time).unwrap();
            assert_eq!(actual, expected, "t={time}");
        }
    }

    #[test]
    fn totp_six_digit_codes_are_suffixes_of_eight_digit_vectors() {
        assert_eq!(
            generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 6, 30, 59).unwrap(),
            "287082"
        );
        assert_eq!(
            generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 6, 30, 1_111_111_109).unwrap(),
            "081804"
        );
        // 4 位和 10 位也支持（10 位不会溢出）。
        let four = generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 4, 30, 59).unwrap();
        assert_eq!(four, "7082");
        let ten = generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 10, 30, 59).unwrap();
        assert_eq!(ten.len(), 10);
        assert!(ten.ends_with("94287082"), "{ten}");
    }

    #[test]
    fn totp_custom_period_and_base32_entry_points_agree() {
        let secret32 = base32_encode(RFC_SHA1_SECRET);
        // 60 秒周期：t=59 落在 counter 0（8 位 84755224），t=60 落在 counter 1（8 位 94287082）。
        let first = generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 8, 60, 59).unwrap();
        assert_eq!(first, "84755224");
        assert_eq!(
            generate_totp_base32(&secret32, TotpAlgorithm::Sha1, 8, 60, 59).unwrap(),
            first
        );
        assert_eq!(
            generate_totp_base32(&secret32, TotpAlgorithm::Sha1, 8, 60, 60).unwrap(),
            "94287082"
        );
        // 小写、带空格、无填充的密钥都可以（Base32 归一化容忍这些写法）。
        let grouped = secret32
            .trim_end_matches('=')
            .as_bytes()
            .chunks(4)
            .map(|chunk| std::str::from_utf8(chunk).unwrap())
            .collect::<Vec<_>>()
            .join(" ");
        assert_eq!(
            generate_totp_base32(&grouped.to_lowercase(), TotpAlgorithm::Sha1, 8, 60, 59)
                .unwrap(),
            first
        );
        // 30 秒周期的 RFC 向量不受影响。
        assert_eq!(
            generate_totp_base32(&secret32, TotpAlgorithm::Sha1, 8, 30, 59).unwrap(),
            "94287082"
        );
    }

    #[test]
    fn totp_for_account_uses_account_parameters_and_never_needs_secret_metadata() {
        let account = TwoFactorAccount::new("GitHub", "alice", TotpAlgorithm::Sha256, 8, 30).unwrap();
        let secret32 = base32_encode(RFC_SHA256_SECRET);
        let code = generate_totp_for_account(&account, &secret32, 59).unwrap();
        assert_eq!(code, "46119246");
        assert_eq!(account.code(&secret32, 59).unwrap(), "46119246");
        // 账户 JSON 不含密钥字段。
        let json = serde_json::to_string(&account).unwrap();
        assert!(!json.contains("secret"), "{json}");
        assert!(!json.contains(&secret32), "{json}");
        assert!(json.contains("\"createdAtMs\""), "{json}");
        assert!(json.contains("\"algorithm\":\"sha256\""), "{json}");
    }

    #[test]
    fn hotp_and_totp_validate_parameters() {
        assert_eq!(
            hotp(RFC_SHA1_SECRET, 0, TotpAlgorithm::Sha1, 3),
            Err(TotpError::InvalidDigits)
        );
        assert_eq!(
            hotp(RFC_SHA1_SECRET, 0, TotpAlgorithm::Sha1, 11),
            Err(TotpError::InvalidDigits)
        );
        assert_eq!(
            hotp(&[], 0, TotpAlgorithm::Sha1, 6),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 6, 0, 59),
            Err(TotpError::InvalidPeriod)
        );
        assert_eq!(
            generate_totp(RFC_SHA1_SECRET, TotpAlgorithm::Sha1, 6, 601, 59),
            Err(TotpError::InvalidPeriod)
        );
        assert_eq!(
            generate_totp(&[], TotpAlgorithm::Sha1, 6, 30, 59),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            generate_totp_base32("not base32!", TotpAlgorithm::Sha1, 6, 30, 59),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            generate_totp_base32("", TotpAlgorithm::Sha1, 6, 30, 59),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            validate_totp_params(4, 1),
            Ok(())
        );
        assert_eq!(validate_totp_params(10, 600), Ok(()));
        assert_eq!(validate_totp_params(0, 30), Err(TotpError::InvalidDigits));
        assert_eq!(validate_totp_params(6, 0), Err(TotpError::InvalidPeriod));
    }

    #[test]
    fn algorithm_names_are_tolerant() {
        assert_eq!(TotpAlgorithm::default(), TotpAlgorithm::Sha1);
        assert_eq!(TotpAlgorithm::Sha1.title(), "SHA1");
        assert_eq!(TotpAlgorithm::Sha256.title(), "SHA256");
        assert_eq!(TotpAlgorithm::Sha512.title(), "SHA512");
        assert_eq!(TotpAlgorithm::from_name("SHA1"), TotpAlgorithm::Sha1);
        assert_eq!(TotpAlgorithm::from_name("sha-1"), TotpAlgorithm::Sha1);
        assert_eq!(TotpAlgorithm::from_name("SHA-256"), TotpAlgorithm::Sha256);
        assert_eq!(TotpAlgorithm::from_name("sha_256"), TotpAlgorithm::Sha256);
        assert_eq!(TotpAlgorithm::from_name("sha512"), TotpAlgorithm::Sha512);
        assert_eq!(TotpAlgorithm::from_name("SHA-512"), TotpAlgorithm::Sha512);
        assert_eq!(TotpAlgorithm::from_name("md5"), TotpAlgorithm::Sha1);
        assert_eq!(TotpAlgorithm::from_name(""), TotpAlgorithm::Sha1);
        assert_eq!(serde_json::to_string(&TotpAlgorithm::Sha256).unwrap(), "\"sha256\"");
        assert_eq!(
            serde_json::from_str::<TotpAlgorithm>("\"sha512\"").unwrap(),
            TotpAlgorithm::Sha512
        );
    }

    #[test]
    fn counter_remaining_and_progress() {
        assert_eq!(totp_counter(59, 30), 1);
        assert_eq!(totp_counter(60, 30), 2);
        assert_eq!(totp_counter(59, 60), 0);
        assert_eq!(totp_counter(123, 0), 123);
        assert_eq!(totp_remaining_seconds(30, 0), 30);
        assert_eq!(totp_remaining_seconds(30, 1), 29);
        assert_eq!(totp_remaining_seconds(30, 29), 1);
        assert_eq!(totp_remaining_seconds(30, 30), 30);
        assert_eq!(totp_remaining_seconds(60, 59), 1);
        assert_eq!(totp_remaining_seconds(0, 5), 1);
        assert_eq!(totp_progress(30, 0), 0.0);
        assert!((totp_progress(30, 15) - 0.5).abs() < 1e-12);
        assert!((totp_progress(30, 29) - 29.0 / 30.0).abs() < 1e-12);
        assert_eq!(totp_remaining_seconds(30, u64::MAX), 30 - (u64::MAX % 30) as u32);
    }

    #[test]
    fn code_grouping_masking_and_display() {
        assert_eq!(group_code("123456"), "123 456");
        assert_eq!(group_code("12345678"), "1234 5678");
        assert_eq!(group_code("1234"), "1234");
        assert_eq!(group_code("123"), "123");
        assert_eq!(group_code(""), "");
        assert_eq!(mask_code("123456"), "••• •••");
        assert_eq!(mask_code("12345678"), "•••• ••••");
        assert_eq!(display_code("123456", false), "123 456");
        assert_eq!(display_code("123456", true), "••• •••");
    }

    // MARK: 账户与草稿

    #[test]
    fn account_metadata_is_validated_and_has_localized_text() {
        let account = TwoFactorAccount::new(" GitHub ", " alice ", TotpAlgorithm::Sha1, 6, 30).unwrap();
        assert_eq!(account.issuer, "GitHub");
        assert_eq!(account.name, "alice");
        assert_eq!(account.title(), "GitHub");
        assert_eq!(account.subtitle(), "alice");
        assert_eq!(account.detail(Language::Zh), "SHA1 · 6 位 · 30 秒");
        assert_eq!(account.detail(Language::En), "SHA1 · 6 digits · 30s");
        assert_eq!(account.initial(), "G");
        assert!(account.created_at_ms > 0);
        assert!(account.matches("github"));
        assert!(account.matches("ALICE"));
        assert!(account.matches("sha1"));
        assert!(account.matches("位"));
        assert!(account.matches("digits"));
        assert!(!account.matches("gitlab"));
        assert!(!account.matches("   "));
        assert_eq!(account.validate(), Ok(()));

        // 没有 issuer 时标题/头像退回账户名；issuer 与 name 相同时不重复显示副标题。
        let solo = TwoFactorAccount::new("", "alice", TotpAlgorithm::Sha1, 6, 30).unwrap();
        assert_eq!(solo.title(), "alice");
        assert_eq!(solo.subtitle(), "");
        assert_eq!(solo.initial(), "A");
        let same = TwoFactorAccount::new("alice", "alice", TotpAlgorithm::Sha1, 6, 30).unwrap();
        assert_eq!(same.subtitle(), "");
        let only_issuer = TwoFactorAccount::new("ACME", "", TotpAlgorithm::Sha1, 6, 30).unwrap();
        assert_eq!(only_issuer.name, "ACME");
        assert_eq!(only_issuer.title(), "ACME");
        assert_eq!(only_issuer.subtitle(), "");
    }

    #[test]
    fn account_new_rejects_invalid_input() {
        assert_eq!(
            TwoFactorAccount::new("", "  ", TotpAlgorithm::Sha1, 6, 30),
            Err(TotpError::MissingLabel)
        );
        assert_eq!(
            TwoFactorAccount::new("A", "b", TotpAlgorithm::Sha1, 3, 30),
            Err(TotpError::InvalidDigits)
        );
        assert_eq!(
            TwoFactorAccount::new("A", "b", TotpAlgorithm::Sha1, 11, 30),
            Err(TotpError::InvalidDigits)
        );
        assert_eq!(
            TwoFactorAccount::new("A", "b", TotpAlgorithm::Sha1, 6, 0),
            Err(TotpError::InvalidPeriod)
        );
        assert_eq!(
            TwoFactorAccount::new("A", "b", TotpAlgorithm::Sha1, 6, 601),
            Err(TotpError::InvalidPeriod)
        );
    }

    #[test]
    fn account_serde_is_lenient_and_omits_secret() {
        let account = TwoFactorAccount {
            id: Uuid::parse_str("11111111-2222-4333-8444-555555555555").unwrap(),
            issuer: "GitHub".into(),
            name: "alice".into(),
            algorithm: TotpAlgorithm::Sha256,
            digits: 8,
            period: 60,
            created_at_ms: 1_700_000_000_000,
        };
        let json = serde_json::to_string(&account).unwrap();
        let back: TwoFactorAccount = serde_json::from_str(&json).unwrap();
        assert_eq!(back, account);
        // 缺少可选字段时回落默认算法/位数/周期/时间。
        let partial: TwoFactorAccount = serde_json::from_str(
            r#"{"id":"11111111-2222-4333-8444-555555555555","issuer":"X","name":"y"}"#,
        )
        .unwrap();
        assert_eq!(partial.algorithm, TotpAlgorithm::Sha1);
        assert_eq!(partial.digits, 6);
        assert_eq!(partial.period, 30);
        assert_eq!(partial.created_at_ms, 0);
        assert!(serde_json::from_str::<TwoFactorAccount>(r#"{"issuer":"X"}"#).is_err());
    }

    #[test]
    fn draft_validates_normalizes_and_builds_account() {
        let mut draft = OtpAuthDraft::new(" GitHub ", " alice ", "jbsw y3dp-ehpk3pxp");
        draft.algorithm = TotpAlgorithm::Sha256;
        draft.digits = 8;
        draft.period = 60;
        let validated = draft.validated().unwrap();
        assert_eq!(validated.issuer, "GitHub");
        assert_eq!(validated.name, "alice");
        assert_eq!(validated.secret, "JBSWY3DPEHPK3PXP");
        assert_eq!(validated.algorithm, TotpAlgorithm::Sha256);
        assert_eq!(validated.digits, 8);
        assert_eq!(validated.period, 60);

        // 空账户名回退为发行方；标题全空报错。
        let only_issuer = OtpAuthDraft::new("ACME", "  ", "JBSWY3DPEHPK3PXP").validated().unwrap();
        assert_eq!(only_issuer.name, "ACME");
        let no_title = OtpAuthDraft::new(" ", " ", "JBSWY3DPEHPK3PXP").validated();
        assert_eq!(no_title, Err(TotpError::MissingLabel));

        // 密钥过短 / 非 Base32 / 参数越界。
        let short_secret = base32_encode(b"123456");
        assert_eq!(
            OtpAuthDraft::new("A", "b", short_secret).validated(),
            Err(TotpError::SecretTooShort { minimum_bytes: 10 })
        );
        assert_eq!(
            OtpAuthDraft::new("A", "b", "not base32!").validated(),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            OtpAuthDraft::new("A", "b", "").validated(),
            Err(TotpError::InvalidSecret)
        );
        let mut bad_digits = OtpAuthDraft::new("A", "b", "JBSWY3DPEHPK3PXP");
        bad_digits.digits = 3;
        assert_eq!(bad_digits.validated(), Err(TotpError::InvalidDigits));
        let mut bad_period = OtpAuthDraft::new("A", "b", "JBSWY3DPEHPK3PXP");
        bad_period.period = 0;
        assert_eq!(bad_period.validated(), Err(TotpError::InvalidPeriod));

        // 生成账户：密钥不进入账户；可指定 id 与创建时间。
        let id = Uuid::parse_str("11111111-2222-4333-8444-555555555555").unwrap();
        let account = validated.to_account_at(id, 42).unwrap();
        assert_eq!(account.id, id);
        assert_eq!(account.created_at_ms, 42);
        assert_eq!(account.issuer, "GitHub");
        assert_eq!(account.digits, 8);
        assert_eq!(account.period, 60);
        assert_eq!(account.algorithm, TotpAlgorithm::Sha256);
        let generated = validated.to_account().unwrap();
        assert!(generated.created_at_ms > 0);
        assert_ne!(generated.id, Uuid::nil());
        assert_eq!(TwoFactorAccount::from_draft(&validated).unwrap().issuer, "GitHub");
        assert_eq!(
            TwoFactorAccount::from_draft_at(&validated, id, 7).unwrap().created_at_ms,
            7
        );
    }

    // MARK: otpauth 解析

    const SECRET: &str = "JBSWY3DPEHPK3PXP";

    #[test]
    fn parses_full_otpauth_uri() {
        let link = format!(
            "otpauth://totp/GitHub:alice?secret={SECRET}&issuer=GitHub&algorithm=SHA256&digits=8&period=60"
        );
        let draft = parse_otpauth(&link).unwrap();
        assert_eq!(draft.issuer, "GitHub");
        assert_eq!(draft.name, "alice");
        assert_eq!(draft.secret, SECRET);
        assert_eq!(draft.algorithm, TotpAlgorithm::Sha256);
        assert_eq!(draft.digits, 8);
        assert_eq!(draft.period, 60);
        assert_eq!(draft.display_title(), "GitHub");
    }

    #[test]
    fn parses_defaults_and_label_only_forms() {
        let draft = parse_otpauth(&format!("otpauth://totp/alice?secret={SECRET}")).unwrap();
        assert_eq!(draft.issuer, "");
        assert_eq!(draft.name, "alice");
        assert_eq!(draft.algorithm, TotpAlgorithm::Sha1);
        assert_eq!(draft.digits, 6);
        assert_eq!(draft.period, 30);
        assert_eq!(draft.display_title(), "alice");

        // 未知算法回落 SHA1；显式 SHA-1 / sha_512 可识别。
        let unknown = parse_otpauth(&format!(
            "otpauth://totp/alice?secret={SECRET}&algorithm=MD5"
        ))
        .unwrap();
        assert_eq!(unknown.algorithm, TotpAlgorithm::Sha1);
        let dashed = parse_otpauth(&format!(
            "otpauth://totp/alice?secret={SECRET}&algorithm=SHA-512"
        ))
        .unwrap();
        assert_eq!(dashed.algorithm, TotpAlgorithm::Sha512);
        let underscored = parse_otpauth(&format!(
            "otpauth://totp/alice?secret={SECRET}&algorithm=sha_256"
        ))
        .unwrap();
        assert_eq!(underscored.algorithm, TotpAlgorithm::Sha256);

        // 标签里带冒号拆 issuer/name；没有冒号则整段是 name。
        let labelled = parse_otpauth(&format!(
            "otpauth://totp/Example%20Inc:bob%40example.com?secret={SECRET}"
        ))
        .unwrap();
        assert_eq!(labelled.issuer, "Example Inc");
        assert_eq!(labelled.name, "bob@example.com");

        let no_colon = parse_otpauth(&format!("otpauth://totp/Example%20Inc?secret={SECRET}")).unwrap();
        assert_eq!(no_colon.issuer, "");
        assert_eq!(no_colon.name, "Example Inc");
    }

    #[test]
    fn query_issuer_wins_and_plus_is_space() {
        let draft = parse_otpauth(&format!(
            "otpauth://totp/Old:bob?secret={SECRET}&issuer=My+App&issuer=Second"
        ))
        .unwrap();
        assert_eq!(draft.issuer, "My App");
        assert_eq!(draft.name, "bob");
        // 重复键取第一个。
        let duplicate = parse_otpauth(&format!(
            "otpauth://totp/Issuer:bob?secret={SECRET}&digits=8&digits=6"
        ))
        .unwrap();
        assert_eq!(duplicate.digits, 8);
        // 键名统一小写；issuer 为空时回退 label issuer。
        let fallback = parse_otpauth(&format!(
            "otpauth://totp/LabelIssuer:bob?SECRET={SECRET}&ISSUER="
        ))
        .unwrap();
        assert_eq!(fallback.issuer, "LabelIssuer");
        assert_eq!(fallback.secret, SECRET);
    }

    #[test]
    fn parses_links_inside_arbitrary_text_and_case_insensitively() {
        let link = format!("otpauth://totp/Example:bob?secret={SECRET}&digits=6");
        let text = format!(
            "Scan this QR code:\n{link}\nOr paste it into the app. Another link: otpauth://totp/Other:carol?secret={SECRET}"
        );
        let draft = parse_otpauth(&text).unwrap();
        assert_eq!(draft.issuer, "Example");
        assert_eq!(draft.name, "bob");

        let upper = format!("OTPAUTH://TOTP/Example:bob?SECRET={SECRET}");
        let draft = parse_otpauth(&upper).unwrap();
        assert_eq!(draft.name, "bob");
        assert_eq!(draft.secret, SECRET);

        assert_eq!(
            first_otpauth_link(&text).unwrap(),
            link
        );
        assert_eq!(
            first_otpauth_link("https://example.com/otpauth"),
            None
        );
        assert_eq!(first_otpauth_link("no link here"), None);
        // 前导非 ASCII 文本也能找到链接。
        let chinese = format!("二维码内容：{link}");
        assert_eq!(parse_otpauth(&chinese).unwrap().name, "bob");
        // 不完整的 otpauth 关键字会被跳过，继续找后面的合法链接。
        let skipped = format!("otpauth is a scheme. {link}");
        assert_eq!(parse_otpauth(&skipped).unwrap().name, "bob");
    }

    #[test]
    fn rejects_migration_hotp_and_missing_links() {
        assert_eq!(parse_otpauth("hello"), Err(TotpError::MissingLink));
        assert_eq!(parse_otpauth(""), Err(TotpError::MissingLink));
        assert_eq!(
            parse_otpauth("otpauth-migration://offline?data=abc"),
            Err(TotpError::MigrationNotSupported)
        );
        assert_eq!(
            parse_otpauth(&format!("otpauth://hotp/Example:bob?secret={SECRET}&counter=1")),
            Err(TotpError::CounterBasedNotSupported)
        );
        assert_eq!(
            parse_otpauth(&format!("otpauth://steam/Example:bob?secret={SECRET}")),
            Err(TotpError::MissingLink)
        );
        assert_eq!(
            parse_otpauth(&format!("otpauth://totp/Example:bob")),
            Err(TotpError::MissingSecret)
        );
        assert_eq!(
            parse_otpauth(&format!("otpauth://totp/Example:bob?secret=")),
            Err(TotpError::MissingSecret)
        );
        // 缺少标题先报 MissingLabel；有标题但密钥非法时报 InvalidSecret。
        assert_eq!(parse_otpauth("otpauth://totp/?secret=abc"), Err(TotpError::MissingLabel));
        assert_eq!(
            parse_otpauth("otpauth://totp/Example:bob?secret=not-base32!"),
            Err(TotpError::InvalidSecret)
        );
    }

    #[test]
    fn rejects_invalid_secret_digits_period_and_label() {
        assert_eq!(
            parse_otpauth("otpauth://totp/Example:bob?secret=not-base32!"),
            Err(TotpError::InvalidSecret)
        );
        assert_eq!(
            parse_otpauth("otpauth://totp/Example:bob?secret=JBSW"),
            Err(TotpError::SecretTooShort { minimum_bytes: 10 })
        );
        let short_secret = base32_encode(b"123456");
        assert_eq!(
            parse_otpauth(&format!("otpauth://totp/Example:bob?secret={short_secret}")),
            Err(TotpError::SecretTooShort { minimum_bytes: 10 })
        );
        for digits in ["3", "11", "0", "abc", "-1", "6.5"] {
            assert_eq!(
                parse_otpauth(&format!(
                    "otpauth://totp/Example:bob?secret={SECRET}&digits={digits}"
                )),
                Err(TotpError::InvalidDigits),
                "digits={digits}"
            );
        }
        for period in ["0", "601", "abc", "-30", "30.5"] {
            assert_eq!(
                parse_otpauth(&format!(
                    "otpauth://totp/Example:bob?secret={SECRET}&period={period}"
                )),
                Err(TotpError::InvalidPeriod),
                "period={period}"
            );
        }
        assert_eq!(
            parse_otpauth(&format!("otpauth://totp/?secret={SECRET}")),
            Err(TotpError::MissingLabel)
        );
        assert_eq!(
            parse_otpauth(&format!("otpauth://totp/%20?secret={SECRET}")),
            Err(TotpError::MissingLabel)
        );
        // 空 digits/period 参数按缺省处理。
        let empty_params = parse_otpauth(&format!(
            "otpauth://totp/Example:bob?secret={SECRET}&digits=&period="
        ))
        .unwrap();
        assert_eq!(empty_params.digits, 6);
        assert_eq!(empty_params.period, 30);
    }

    #[test]
    fn malformed_percent_escape_falls_back_to_raw_text() {
        // 标签中的非法百分号转义原样保留。
        let draft = parse_otpauth(&format!("otpauth://totp/My%ZZApp:alice?secret={SECRET}")).unwrap();
        assert_eq!(draft.issuer, "My%ZZApp");
        assert_eq!(draft.name, "alice");
        // query 里的 issuer 同样在解码失败时原样保留，并优先于标签 issuer。
        let query = parse_otpauth(&format!(
            "otpauth://totp/Label:alice?secret={SECRET}&issuer=Acme%ZZ"
        ))
        .unwrap();
        assert_eq!(query.issuer, "Acme%ZZ");
    }

    #[test]
    fn parsed_draft_produces_working_account() {
        let draft = parse_otpauth(&format!(
            "otpauth://totp/ACME:carol?secret={SECRET}&algorithm=SHA1&digits=6&period=30"
        ))
        .unwrap();
        let account = draft.to_account().unwrap();
        let secret_bytes = base32_decode(SECRET).unwrap();
        for time in [0u64, 59, 1_700_000_000, 2_000_000_000] {
            assert_eq!(
                account.code(&draft.secret, time).unwrap(),
                generate_totp(&secret_bytes, TotpAlgorithm::Sha1, 6, 30, time).unwrap()
            );
        }
    }

    #[test]
    fn error_messages_are_localized() {
        assert_eq!(TotpError::MissingLabel.to_string(), "请填写发行方或账户名");
        assert_eq!(TotpError::MissingLabel.message(Language::En), "Enter an issuer or account name");
        assert!(TotpError::SecretTooShort { minimum_bytes: 10 }
            .to_string()
            .contains("太短"));
        assert!(TotpError::InvalidDigits.message(Language::En).contains("4 and 10"));
        assert!(TotpError::InvalidPeriod.message(Language::En).contains("1 and 600"));
        assert!(TotpError::MigrationNotSupported.to_string().contains("迁移"));
        assert!(TotpError::CounterBasedNotSupported.message(Language::En).contains("HOTP"));
        assert!(TotpError::MissingSecret.to_string().contains("secret"));
    }
}
