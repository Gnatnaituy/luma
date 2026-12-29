//! v2 DNS-SD 发现、TXT 记录与端点候选（docs/sync-protocol-v2.md §3）。
//!
//! 发现只提供地址提示：TXT 未经认证，匹配 `id` 只用于路由；真正的身份证明
//! 始终是配对派生的方向凭据与 AEAD。

use std::collections::BTreeMap;
use std::net::IpAddr;

use crate::error::ProtocolError;
use crate::sync::Platform;
use crate::util::{hex_lower_encode, is_canonical_uuid_lower, is_lan_ip, normalize_host};

/// DNS-SD 服务类型（不带尾点）。
pub const SERVICE_TYPE: &str = "_luma2._tcp";
/// DNS-SD 浏览形式的完整服务类型（带尾点）。
pub const SERVICE_TYPE_DNS: &str = "_luma2._tcp.";
/// TXT schema 版本（`txtvers`），独立于协议版本。
pub const TXT_SCHEMA_VERSION: u32 = 2;
/// TXT `proto` 值（v2 协议主版本）。
pub const TXT_PROTOCOL_VERSION: u32 = 2;

/// TXT 中的粗粒度角色提示；仅用于展示/诊断，不参与授权，也不用于拒绝匹配。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Role {
    Desktop,
    Mobile,
}

impl Role {
    pub const fn as_str(self) -> &'static str {
        match self {
            Role::Desktop => "desktop",
            Role::Mobile => "mobile",
        }
    }

    /// 大小写不敏感解析；未知值返回 `None`（调用方应忽略，不得因此拒绝服务）。
    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "desktop" => Some(Role::Desktop),
            "mobile" => Some(Role::Mobile),
            _ => None,
        }
    }

    /// 平台 → 粗粒度角色提示：Android 为 `mobile`，macOS/Windows（及未知平台）为 `desktop`。
    pub fn for_platform(platform: &Platform) -> Self {
        match platform {
            Platform::Android => Role::Mobile,
            _ => Role::Desktop,
        }
    }
}

/// DNS-SD 实例名：`Luma-<deviceId 前 8 个字符>`；仅用于展示，不得用于身份匹配。
pub fn service_instance_name(device_id: &str) -> Result<String, ProtocolError> {
    if !is_canonical_uuid_lower(device_id) {
        return Err(ProtocolError::BadRequest);
    }
    Ok(format!("Luma-{}", &device_id[..8]))
}

/// 待广播的规范 v2 TXT 记录。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TxtRecord {
    device_id: String,
    role: Role,
}

impl TxtRecord {
    pub fn new(device_id: &str, role: Role) -> Result<Self, ProtocolError> {
        if !is_canonical_uuid_lower(device_id) {
            return Err(ProtocolError::BadRequest);
        }
        Ok(Self {
            device_id: device_id.to_string(),
            role,
        })
    }

    /// 由平台自动选择粗粒度角色提示。
    pub fn for_platform(device_id: &str, platform: &Platform) -> Result<Self, ProtocolError> {
        Self::new(device_id, Role::for_platform(platform))
    }

    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn role(&self) -> Role {
        self.role
    }

    /// 有序键值对：`txtvers=2`、`proto=2`、`id=<uuid>`、`role=<desktop|mobile>`。
    pub fn pairs(&self) -> Vec<(String, String)> {
        vec![
            ("txtvers".to_string(), TXT_SCHEMA_VERSION.to_string()),
            ("proto".to_string(), TXT_PROTOCOL_VERSION.to_string()),
            ("id".to_string(), self.device_id.clone()),
            ("role".to_string(), self.role.as_str().to_string()),
        ]
    }

    /// DNS TXT 记录 wire 编码：逐项 `1 字节长度 + UTF-8 "key=value"`，无分隔符。
    pub fn encode_wire(&self) -> Result<Vec<u8>, ProtocolError> {
        let mut out = Vec::new();
        for (key, value) in self.pairs() {
            let entry = format!("{}={}", key, value);
            let bytes = entry.as_bytes();
            if bytes.is_empty() || bytes.len() > 255 {
                return Err(ProtocolError::BadRequest);
            }
            if out.len() + 1 + bytes.len() > u16::MAX as usize {
                return Err(ProtocolError::BadRequest);
            }
            out.push(bytes.len() as u8);
            out.extend_from_slice(bytes);
        }
        Ok(out)
    }

    /// wire 编码的小写十六进制（黄金向量用）。
    pub fn encode_wire_hex(&self) -> Result<String, ProtocolError> {
        Ok(hex_lower_encode(&self.encode_wire()?))
    }

    /// 解析 TXT wire 记录（长度前缀），未知键/未知取值忽略并保留在 `unknown`。
    pub fn decode_wire(bytes: &[u8]) -> Result<ParsedTxt, ProtocolError> {
        decode_txt_wire(bytes)
    }
}

/// 解析后的 TXT 记录；保留已知字段与未知键。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ParsedTxt {
    pub txtvers: Option<u32>,
    pub proto: Option<u32>,
    pub id: Option<String>,
    pub role: Option<String>,
    pub unknown: BTreeMap<String, String>,
}

impl ParsedTxt {
    /// 从任意键值对解析（例如平台 DNS-SD API 返回的 map）。
    /// 值去首尾空白；`role` 归一为小写；未知键忽略并保留；重复键后者覆盖前者。
    pub fn from_pairs<I, K, V>(pairs: I) -> Self
    where
        I: IntoIterator<Item = (K, V)>,
        K: AsRef<str>,
        V: AsRef<str>,
    {
        let mut parsed = Self::default();
        for (key, value) in pairs {
            let key = key.as_ref().trim();
            let value = value.as_ref().trim();
            match key {
                "txtvers" => parsed.txtvers = value.parse::<u32>().ok(),
                "proto" => parsed.proto = value.parse::<u32>().ok(),
                "id" => parsed.id = Some(value.to_string()),
                "role" => parsed.role = Some(value.to_ascii_lowercase()),
                other => {
                    if !other.is_empty() {
                        parsed
                            .unknown
                            .insert(other.to_string(), value.to_string());
                    }
                }
            }
        }
        parsed
    }

    /// 是否与已配对设备 ID 匹配：`proto == 2` 且 `id` 去空白后大小写敏感相等。
    /// `txtvers` 与 `role` 不参与匹配（粗粒度提示，未知值不得导致拒绝）。
    pub fn matches_peer(&self, peer_device_id: &str) -> bool {
        self.proto == Some(TXT_PROTOCOL_VERSION)
            && self.id.as_deref() == Some(peer_device_id.trim())
    }

    /// 角色提示是否等于给定值（仅用于展示/诊断）。
    pub fn has_role(&self, role: Role) -> bool {
        self.role.as_deref() == Some(role.as_str())
    }
}

/// 解析 DNS TXT wire 记录：逐项读取 1 字节长度 + UTF-8 条目；不含 `=` 或空键的
/// 条目忽略；截断或非 UTF-8 返回 400 `bad_request`。
pub fn decode_txt_wire(bytes: &[u8]) -> Result<ParsedTxt, ProtocolError> {
    let mut pairs: Vec<(String, String)> = Vec::new();
    let mut index = 0usize;
    while index < bytes.len() {
        let length = bytes[index] as usize;
        index += 1;
        if index + length > bytes.len() {
            return Err(ProtocolError::BadRequest);
        }
        let entry =
            std::str::from_utf8(&bytes[index..index + length]).map_err(|_| ProtocolError::BadRequest)?;
        index += length;
        if let Some((key, value)) = entry.split_once('=') {
            if !key.trim().is_empty() {
                pairs.push((key.trim().to_string(), value.to_string()));
            }
        }
    }
    Ok(ParsedTxt::from_pairs(pairs))
}

/// 归一化端点 `host:port`（host 规则见 [`normalize_host`]；端口不得为 0）。
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct Endpoint {
    host: String,
    port: u16,
}

impl Endpoint {
    pub fn new(host: &str, port: u16) -> Result<Self, ProtocolError> {
        let host = normalize_host(host)?;
        if port == 0 {
            return Err(ProtocolError::BadRequest);
        }
        Ok(Self { host, port })
    }

    pub fn host(&self) -> &str {
        &self.host
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// 展示形式：IPv6 加方括号。
    pub fn display(&self) -> String {
        if self.host.contains(':') {
            format!("[{}]:{}", self.host, self.port)
        } else {
            format!("{}:{}", self.host, self.port)
        }
    }
}

/// 端点是否满足纯逻辑可判定的局域网安全边界：
/// - IP 字面量必须通过 [`is_lan_ip`]（IPv4 私有/链路本地/CGNAT，IPv6 ULA/链路本地，
///   IPv4-mapped 按 IPv4）；
/// - 主机名拒绝 `localhost` 与 `*.localhost`；其余主机名需宿主解析后对解析出的
///   每个候选 IP 再执行 [`is_lan_ip`] 校验。
pub fn is_lan_endpoint(endpoint: &Endpoint) -> bool {
    let host = endpoint.host();
    if let Ok(ip) = host.parse::<IpAddr>() {
        return is_lan_ip(ip);
    }
    !(host == "localhost" || host.ends_with(".localhost"))
}

/// 发现端点优先级（数值越小越优先）：
/// 0 = IPv4 非链路本地（私有/CGNAT）；1 = IPv6 ULA；2 = IPv4 链路本地；
/// 3 = IPv6 链路本地；4 = 不在允许范围（调用方丢弃）；5 = 主机名。
pub fn discovery_priority(endpoint: &Endpoint) -> u8 {
    match endpoint.host().parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => {
            let octets = v4.octets();
            if octets[0] == 169 && octets[1] == 254 {
                2
            } else if is_lan_ip(IpAddr::V4(v4)) {
                0
            } else {
                4
            }
        }
        Ok(IpAddr::V6(v6)) => {
            let segments = v6.segments();
            if (segments[0] & 0xfe00) == 0xfc00 {
                1
            } else if (segments[0] & 0xffc0) == 0xfe80 {
                3
            } else {
                4
            }
        }
        Err(_) => 5,
    }
}

/// 对发现端点按优先级稳定排序（同优先级保持输入顺序）。
pub fn sort_discovered_endpoints(endpoints: &mut [Endpoint]) {
    endpoints.sort_by_key(discovery_priority);
}

/// v2 候选链（docs/sync-protocol-v2.md §3.5）：
/// 1. 发现端点（过滤非局域网/非法、按首次出现去重，最多 2 个）；
/// 2. 最近一次鉴权成功的端点（1 个）；
/// 3. 配对邀请初始端点（1 个）；
/// 去重按归一化 `(host, port)`，总数最多 4 个。调用方按返回顺序逐个尝试，
/// 仅在网络层错误时换下一个。
pub fn select_candidates(
    discovered: &[Endpoint],
    last_known: Option<&Endpoint>,
    invite_seed: Option<&Endpoint>,
) -> Vec<Endpoint> {
    let mut out: Vec<Endpoint> = Vec::new();
    let mut discovered_count = 0usize;
    for endpoint in discovered {
        if discovered_count >= 2 {
            break;
        }
        if !is_lan_endpoint(endpoint) || out.contains(endpoint) {
            continue;
        }
        out.push(endpoint.clone());
        discovered_count += 1;
    }
    for endpoint in [last_known, invite_seed].into_iter().flatten() {
        if out.len() >= 4 {
            break;
        }
        if !is_lan_endpoint(endpoint) || out.contains(endpoint) {
            continue;
        }
        out.push(endpoint.clone());
    }
    out
}
