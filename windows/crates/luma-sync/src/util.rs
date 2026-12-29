//! 基础编码、随机数与输入校验（公共内部工具）。

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::error::ProtocolError;

/// 无填充 base64url 编码（RFC 4648 §5）。
pub fn base64url_encode(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}

/// 严格解码无填充 base64url：拒绝填充、非 URL 安全字符与非规范尾比特。
pub fn base64url_decode(text: &str) -> Result<Vec<u8>, ProtocolError> {
    if text.is_empty() {
        return Ok(Vec::new());
    }
    if !text
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err(ProtocolError::BadRequest);
    }
    let decoded = URL_SAFE_NO_PAD
        .decode(text)
        .map_err(|_| ProtocolError::BadRequest)?;
    // 拒绝非规范编码（例如尾比特非零、或可被更短形式表示的输入）。
    if URL_SAFE_NO_PAD.encode(&decoded) != text {
        return Err(ProtocolError::BadRequest);
    }
    Ok(decoded)
}

/// 解码固定长度 base64url，失败时返回调用方指定的错误。
pub fn decode_base64url_fixed<const N: usize>(
    text: &str,
    error: ProtocolError,
) -> Result<[u8; N], ProtocolError> {
    let bytes = base64url_decode(text).map_err(|_| error)?;
    if bytes.len() != N {
        return Err(error);
    }
    let mut out = [0u8; N];
    out.copy_from_slice(&bytes);
    Ok(out)
}

/// 小写十六进制编码。
pub fn hex_lower_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

/// 严格解码小写十六进制（拒绝大写、奇数长度、非法字符）。
pub fn hex_lower_decode(text: &str) -> Result<Vec<u8>, ProtocolError> {
    if text.len() % 2 != 0 {
        return Err(ProtocolError::BadRequest);
    }
    let mut out = Vec::with_capacity(text.len() / 2);
    let bytes = text.as_bytes();
    for pair in bytes.chunks_exact(2) {
        let hi = hex_nibble(pair[0])?;
        let lo = hex_nibble(pair[1])?;
        out.push((hi << 4) | lo);
    }
    Ok(out)
}

fn hex_nibble(byte: u8) -> Result<u8, ProtocolError> {
    match byte {
        b'0'..=b'9' => Ok(byte - b'0'),
        b'a'..=b'f' => Ok(byte - b'a' + 10),
        _ => Err(ProtocolError::BadRequest),
    }
}

/// 从操作系统 CSPRNG（`getrandom`）读取 `N` 字节。
pub fn random_bytes<const N: usize>() -> Result<[u8; N], ProtocolError> {
    let mut out = [0u8; N];
    getrandom::fill(&mut out).map_err(|_| ProtocolError::InternalError)?;
    Ok(out)
}

/// 设备 ID 规范形：小写 8-4-4-4-12 UUID（36 字符）。
pub fn is_canonical_uuid_lower(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.len() != 36 {
        return false;
    }
    for (index, byte) in bytes.iter().enumerate() {
        match index {
            8 | 13 | 18 | 23 => {
                if *byte != b'-' {
                    return false;
                }
            }
            _ => {
                if !(byte.is_ascii_digit() || (b'a'..=b'f').contains(byte)) {
                    return false;
                }
            }
        }
    }
    true
}

pub(crate) fn validate_device_id(value: &str) -> Result<(), ProtocolError> {
    if is_canonical_uuid_lower(value) {
        Ok(())
    } else {
        Err(ProtocolError::BadRequest)
    }
}

/// 展示名规则：1..=128 个 Unicode 码点、≤512 UTF-8 字节、不含控制字符与行分隔符。
pub(crate) fn validate_display_name(value: &str) -> Result<(), ProtocolError> {
    let count = value.chars().count();
    if !(1..=128).contains(&count) || value.len() > 512 {
        return Err(ProtocolError::BadRequest);
    }
    if value
        .chars()
        .any(|c| c.is_control() || c == '\u{2028}' || c == '\u{2029}')
    {
        return Err(ProtocolError::BadRequest);
    }
    Ok(())
}

/// 平台字符串规则：1..=32 字节，ASCII 小写字母/数字/`-`/`_`。
pub(crate) fn validate_platform_str(value: &str) -> Result<(), ProtocolError> {
    if value.is_empty() || value.len() > 32 {
        return Err(ProtocolError::BadRequest);
    }
    if value
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'_')
    {
        Ok(())
    } else {
        Err(ProtocolError::BadRequest)
    }
}

/// 哈希字符串规则：64 个小写十六进制字符。
pub fn is_lowercase_sha256_hex(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// 规范化主机提示：
/// - IPv4 输出点分十进制；IPv6 输出压缩小写形式；IPv4-mapped IPv6 归一为 IPv4；
/// - 主机名转小写并校验 RFC 1123 标签；
/// - 拒绝方括号、zone id、空白、控制字符与非 ASCII 主机名。
pub fn normalize_host(raw: &str) -> Result<String, ProtocolError> {
    let host = raw.trim();
    if host.is_empty() || host.len() > 253 || !host.is_ascii() {
        return Err(ProtocolError::BadRequest);
    }
    if host.contains('[')
        || host.contains(']')
        || host.contains('%')
        || host.bytes().any(|b| b <= 0x20 || b == 0x7f)
    {
        return Err(ProtocolError::BadRequest);
    }
    if let Ok(ip) = host.parse::<IpAddr>() {
        return Ok(normalize_ip(ip));
    }
    // 纯数字与点组成但无法解析为 IP 的字面量（如 192.168.001.1、127.1）不得
    // 被当作主机名接受，避免不同解析器对 IPv4 简写/前导零的不同解释。
    if host.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return Err(ProtocolError::BadRequest);
    }
    let lower = host.to_ascii_lowercase();
    let trimmed = lower.strip_suffix('.').unwrap_or(&lower);
    if trimmed.is_empty() {
        return Err(ProtocolError::BadRequest);
    }
    for label in trimmed.split('.') {
        if label.is_empty() || label.len() > 63 {
            return Err(ProtocolError::BadRequest);
        }
        if label.starts_with('-') || label.ends_with('-') {
            return Err(ProtocolError::BadRequest);
        }
        if !label
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        {
            return Err(ProtocolError::BadRequest);
        }
    }
    Ok(trimmed.to_string())
}

fn normalize_ip(ip: IpAddr) -> String {
    match ip {
        IpAddr::V4(v4) => v4.to_string(),
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => v4.to_string(),
            None => v6.to_string(),
        },
    }
}

/// 邀请里的主机提示：在 [`normalize_host`] 基础上拒绝回环主机名。
pub(crate) fn normalize_invite_host(raw: &str) -> Result<String, ProtocolError> {
    let host = normalize_host(raw)?;
    if host == "localhost" || host.ends_with(".localhost") {
        return Err(ProtocolError::BadRequest);
    }
    Ok(host)
}

/// 把 IPv4/Ipv6 地址归一成字符串；仅供测试与展示。
pub fn canonical_ip_string(ip: IpAddr) -> String {
    normalize_ip(ip)
}

/// 私有/链路本地/CGNAT/ULA 地址判断（docs/sync-protocol-v2.md §3.4）。
///
/// IPv4：10/8、172.16/12、192.168/16、169.254/16、100.64/10；
/// IPv6：fc00::/7、fe80::/10；IPv4-mapped IPv6 按 IPv4 判断。
/// 回环（127/8、::1）、未指定、组播与公网地址一律返回 false。
pub fn is_lan_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_lan_ipv4(v4),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return is_lan_ipv4(v4);
            }
            is_lan_ipv6(v6)
        }
    }
}

fn is_lan_ipv4(v4: Ipv4Addr) -> bool {
    let [a, b, _, _] = v4.octets();
    if a == 127 {
        return false;
    }
    a == 10
        || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168)
        || (a == 169 && b == 254)
        || (a == 100 && (64..=127).contains(&b))
}

fn is_lan_ipv6(v6: Ipv6Addr) -> bool {
    let segments = v6.segments();
    (segments[0] & 0xfe00) == 0xfc00 || (segments[0] & 0xffc0) == 0xfe80
}
