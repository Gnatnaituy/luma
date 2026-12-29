//! 成对配对 v2：邀请 URI/手动文本、配对请求/响应、proof 与邀请方认证、
//! 会话过期与限速（docs/sync-protocol-v2.md §4）。

use std::collections::BTreeMap;
use std::fmt;

use serde::{Deserialize, Serialize};

use crate::crypto::{
    hmac_sha256, hmac_sha256_verify, LinkKeys, PairingSecret,
};
use crate::error::ProtocolError;
use crate::sync::Platform;
use crate::util::{
    base64url_encode, decode_base64url_fixed, normalize_invite_host, validate_device_id,
    validate_display_name, validate_platform_str,
};

/// 配对协议版本（请求/响应 `protocol` 字段与 proof 域标签）。
pub const PAIR_PROTOCOL_VERSION: u32 = 2;
/// 邀请 URI 的 `v` 值。
pub const PAIR_INVITE_VERSION: u32 = 2;
/// 邀请 URI 前缀。
pub const PAIR_URI_PREFIX: &str = "luma://pair?";
/// 手动邀请文本首行。
pub const PAIR_MANUAL_HEADER: &str = "luma-pair-v2";
/// 配对会话有效期（秒）。
pub const PAIR_SESSION_TTL_SECONDS: f64 = 600.0;
/// 滑动窗口内最多失败次数。
pub const PAIR_MAX_FAILURES_PER_MINUTE: usize = 5;
/// 失败限速窗口（秒）。
pub const PAIR_FAILURE_WINDOW_SECONDS: f64 = 60.0;
/// 配对 nonce / proof / auth 字节数。
pub const PAIR_NONCE_BYTES: usize = 32;

/// 邀请秘密（二维码/手动文本）的 32 字节 base64url 规范长度。
pub const PAIR_SECRET_BASE64URL_LEN: usize = 43;

/// 一次性配对邀请：邀请方设备 ID、初始端点提示与 32 字节随机秘密。
#[derive(Debug, Clone, PartialEq)]
pub struct PairInvite {
    inviter_device_id: String,
    host: String,
    port: u16,
    secret: PairingSecret,
}

impl PairInvite {
    /// 校验并构造邀请（主机名归一、端口非 0、设备 ID 为小写 UUID）。
    pub fn new(
        inviter_device_id: &str,
        host: &str,
        port: u16,
        secret: PairingSecret,
    ) -> Result<Self, ProtocolError> {
        validate_device_id(inviter_device_id)?;
        let host = normalize_invite_host(host)?;
        if port == 0 {
            return Err(ProtocolError::BadRequest);
        }
        Ok(Self {
            inviter_device_id: inviter_device_id.to_string(),
            host,
            port,
            secret,
        })
    }

    /// 生成新的随机邀请（32 字节秘密）。
    pub fn generate(inviter_device_id: &str, host: &str, port: u16) -> Result<Self, ProtocolError> {
        Self::new(
            inviter_device_id,
            host,
            port,
            PairingSecret::generate()?,
        )
    }

    pub fn inviter_device_id(&self) -> &str {
        &self.inviter_device_id
    }

    pub fn host(&self) -> &str {
        &self.host
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn secret(&self) -> &PairingSecret {
        &self.secret
    }

    /// 二维码/链接形式（参数顺序固定）：
    /// `luma://pair?v=2&inviter=<uuid>&host=<host>&port=<port>&key=<base64url>`
    pub fn to_uri(&self) -> String {
        format!(
            "{}v={}&inviter={}&host={}&port={}&key={}",
            PAIR_URI_PREFIX,
            PAIR_INVITE_VERSION,
            percent_encode(&self.inviter_device_id),
            percent_encode(&self.host),
            self.port,
            self.secret.to_base64url()
        )
    }

    /// 可复制的多行手动文本（UTF-8、LF 换行、无尾随换行）：
    /// ```text
    /// luma-pair-v2
    /// inviter=<uuid>
    /// host=<host>
    /// port=<port>
    /// key=<base64url>
    /// ```
    pub fn to_manual_text(&self) -> String {
        format!(
            "{}\ninviter={}\nhost={}\nport={}\nkey={}",
            PAIR_MANUAL_HEADER,
            self.inviter_device_id,
            self.host,
            self.port,
            self.secret.to_base64url()
        )
    }

    /// 统一入口：以 `luma://` 开头按 URI 解析，否则按手动文本解析。
    pub fn parse(text: &str) -> Result<Self, ProtocolError> {
        let trimmed = text.trim();
        if trimmed.starts_with("luma://") {
            Self::parse_uri(trimmed)
        } else {
            Self::parse_manual_text(trimmed)
        }
    }

    /// 严格解析邀请 URI：未知/重复/缺失参数、非法 percent 编码、非规范 base64url
    /// 一律 400；`v != 2` 返回 426。
    pub fn parse_uri(text: &str) -> Result<Self, ProtocolError> {
        let trimmed = text.trim();
        let query = trimmed
            .strip_prefix(PAIR_URI_PREFIX)
            .ok_or(ProtocolError::BadRequest)?;
        if query.is_empty() || query.contains('#') {
            return Err(ProtocolError::BadRequest);
        }
        let mut values: BTreeMap<String, String> = BTreeMap::new();
        for part in query.split('&') {
            if part.is_empty() {
                return Err(ProtocolError::BadRequest);
            }
            let (raw_key, raw_value) = part.split_once('=').ok_or(ProtocolError::BadRequest)?;
            let key = percent_decode(raw_key)?;
            let value = percent_decode(raw_value)?;
            if !matches!(key.as_str(), "v" | "inviter" | "host" | "port" | "key") {
                return Err(ProtocolError::BadRequest);
            }
            if values.insert(key, value).is_some() {
                return Err(ProtocolError::BadRequest);
            }
        }
        let version = values.get("v").ok_or(ProtocolError::BadRequest)?;
        if version != "2" {
            return Err(ProtocolError::UnsupportedProtocol);
        }
        let inviter = values
            .get("inviter")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let host = values
            .get("host")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let port_raw = values
            .get("port")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let key = values.get("key").ok_or(ProtocolError::BadRequest)?.clone();
        Self::from_parts(&inviter, &host, &port_raw, &key)
    }

    /// 解析多行手动文本：忽略空行与行首尾空白，首行必须是 `luma-pair-v2`，
    /// 后续为 `inviter=`/`host=`/`port=`/`key=`（顺序任意、不可重复/缺失/未知）。
    pub fn parse_manual_text(text: &str) -> Result<Self, ProtocolError> {
        let normalized = text.replace("\r\n", "\n");
        let lines: Vec<&str> = normalized
            .split('\n')
            .map(|line| line.trim())
            .filter(|line| !line.is_empty())
            .collect();
        let mut iter = lines.iter();
        let Some(header) = iter.next() else {
            return Err(ProtocolError::BadRequest);
        };
        if *header != PAIR_MANUAL_HEADER {
            return Err(ProtocolError::BadRequest);
        }
        let mut values: BTreeMap<String, String> = BTreeMap::new();
        for line in iter {
            let (raw_key, raw_value) = line.split_once('=').ok_or(ProtocolError::BadRequest)?;
            let key = raw_key.trim();
            let value = raw_value.trim();
            if !matches!(key, "inviter" | "host" | "port" | "key") {
                return Err(ProtocolError::BadRequest);
            }
            if values.insert(key.to_string(), value.to_string()).is_some() {
                return Err(ProtocolError::BadRequest);
            }
        }
        let inviter = values
            .get("inviter")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let host = values
            .get("host")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let port_raw = values
            .get("port")
            .ok_or(ProtocolError::BadRequest)?
            .clone();
        let key = values.get("key").ok_or(ProtocolError::BadRequest)?.clone();
        Self::from_parts(&inviter, &host, &port_raw, &key)
    }

    fn from_parts(
        inviter: &str,
        host: &str,
        port_raw: &str,
        key_raw: &str,
    ) -> Result<Self, ProtocolError> {
        let port = parse_canonical_port(port_raw)?;
        let secret_bytes = decode_base64url_fixed::<PAIR_NONCE_BYTES>(key_raw, ProtocolError::BadRequest)?;
        Self::new(
            inviter,
            host,
            port,
            PairingSecret::from_bytes(secret_bytes),
        )
    }
}

/// 配对请求 JSON（明文；`proof` 证明加入方持有邀请秘密）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairRequest {
    pub protocol: u32,
    pub inviter_device_id: String,
    pub joiner_device_id: String,
    pub joiner_device_name: String,
    pub joiner_platform: Platform,
    pub nonce: String,
    pub proof: String,
}

impl PairRequest {
    /// 生成加入方配对 nonce（32 字节，操作系统 CSPRNG）。
    pub fn generate_nonce() -> Result<[u8; PAIR_NONCE_BYTES], ProtocolError> {
        crate::util::random_bytes::<PAIR_NONCE_BYTES>()
    }

    /// 使用新生成的随机 nonce 构造请求（加入方正常路径）。
    pub fn create_with_random_nonce(
        invite: &PairInvite,
        joiner_device_id: &str,
        joiner_device_name: &str,
        joiner_platform: Platform,
    ) -> Result<Self, ProtocolError> {
        let nonce = Self::generate_nonce()?;
        Self::create(
            invite,
            joiner_device_id,
            joiner_device_name,
            joiner_platform,
            nonce,
        )
    }

    /// 加入方构造请求：`nonce` 为加入方生成的 32 字节随机数，`proof` 由邀请秘密计算。
    pub fn create(
        invite: &PairInvite,
        joiner_device_id: &str,
        joiner_device_name: &str,
        joiner_platform: Platform,
        nonce: [u8; PAIR_NONCE_BYTES],
    ) -> Result<Self, ProtocolError> {
        validate_device_id(invite.inviter_device_id())?;
        validate_device_id(joiner_device_id)?;
        if joiner_device_id == invite.inviter_device_id() {
            return Err(ProtocolError::BadRequest);
        }
        validate_display_name(joiner_device_name)?;
        validate_platform_str(joiner_platform.as_str())?;
        let nonce_b64 = base64url_encode(&nonce);
        let transcript = pair_proof_transcript(
            PAIR_PROTOCOL_VERSION,
            invite.inviter_device_id(),
            joiner_device_id,
            joiner_device_name,
            joiner_platform.as_str(),
            &nonce_b64,
        )?;
        let proof = base64url_encode(&hmac_sha256(invite.secret().as_bytes(), &transcript)?);
        Ok(Self {
            protocol: PAIR_PROTOCOL_VERSION,
            inviter_device_id: invite.inviter_device_id().to_string(),
            joiner_device_id: joiner_device_id.to_string(),
            joiner_device_name: joiner_device_name.to_string(),
            joiner_platform,
            nonce: nonce_b64,
            proof,
        })
    }

    /// 校验字段格式、协议版本与长度；不校验 proof 值。
    pub fn validate_fields(&self) -> Result<(), ProtocolError> {
        if self.protocol != PAIR_PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedProtocol);
        }
        validate_device_id(&self.inviter_device_id)?;
        validate_device_id(&self.joiner_device_id)?;
        if self.inviter_device_id == self.joiner_device_id {
            return Err(ProtocolError::BadRequest);
        }
        validate_display_name(&self.joiner_device_name)?;
        validate_platform_str(self.joiner_platform.as_str())?;
        let _ = decode_base64url_fixed::<PAIR_NONCE_BYTES>(&self.nonce, ProtocolError::BadRequest)?;
        let _ = decode_base64url_fixed::<PAIR_NONCE_BYTES>(&self.proof, ProtocolError::BadRequest)?;
        Ok(())
    }

    /// proof 输入字节串。
    pub fn proof_transcript(&self) -> Result<Vec<u8>, ProtocolError> {
        self.validate_fields()?;
        pair_proof_transcript(
            self.protocol,
            &self.inviter_device_id,
            &self.joiner_device_id,
            &self.joiner_device_name,
            self.joiner_platform.as_str(),
            &self.nonce,
        )
    }

    /// 校验 proof：字段非法 → 400/426；值错误 → 403 `pairing_rejected`。
    pub fn verify_proof(&self, secret: &PairingSecret) -> Result<(), ProtocolError> {
        let transcript = self.proof_transcript()?;
        let provided =
            decode_base64url_fixed::<PAIR_NONCE_BYTES>(&self.proof, ProtocolError::BadRequest)?;
        if hmac_sha256_verify(secret.as_bytes(), &transcript, &provided) {
            Ok(())
        } else {
            Err(ProtocolError::PairingRejected)
        }
    }

    pub fn to_json_string(&self) -> Result<String, ProtocolError> {
        serde_json::to_string(self).map_err(|_| ProtocolError::InternalError)
    }

    pub fn from_json_str(text: &str) -> Result<Self, ProtocolError> {
        serde_json::from_str(text).map_err(|_| ProtocolError::BadRequest)
    }
}

/// 配对响应 JSON（明文；`auth` 证明邀请方也持有邀请秘密）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairResponse {
    pub protocol: u32,
    pub inviter_device_id: String,
    pub inviter_device_name: String,
    pub inviter_platform: Platform,
    pub joiner_device_id: String,
    pub nonce: String,
    pub auth: String,
}

impl PairResponse {
    /// 邀请方构造响应：先校验请求 proof 与邀请方匹配，再计算 `auth`。
    pub fn create(
        invite: &PairInvite,
        request: &PairRequest,
        inviter_device_name: &str,
        inviter_platform: Platform,
    ) -> Result<Self, ProtocolError> {
        if request.protocol != PAIR_PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedProtocol);
        }
        request.validate_fields()?;
        if request.inviter_device_id != invite.inviter_device_id() {
            return Err(ProtocolError::PairingRejected);
        }
        validate_display_name(inviter_device_name)?;
        validate_platform_str(inviter_platform.as_str())?;
        request.verify_proof(invite.secret())?;
        let transcript = pair_auth_transcript(
            PAIR_PROTOCOL_VERSION,
            &request.inviter_device_id,
            inviter_device_name,
            inviter_platform.as_str(),
            &request.joiner_device_id,
            &request.nonce,
            &request.proof,
        )?;
        let auth = base64url_encode(&hmac_sha256(invite.secret().as_bytes(), &transcript)?);
        Ok(Self {
            protocol: PAIR_PROTOCOL_VERSION,
            inviter_device_id: request.inviter_device_id.clone(),
            inviter_device_name: inviter_device_name.to_string(),
            inviter_platform,
            joiner_device_id: request.joiner_device_id.clone(),
            nonce: request.nonce.clone(),
            auth,
        })
    }

    /// 加入方校验邀请方认证并派生链路材料。任何字段不匹配、认证失败或请求本身
    /// 无效都返回 403 `pairing_rejected`（或请求格式错误时的 400/426）。
    pub fn verify_and_derive(
        &self,
        invite: &PairInvite,
        request: &PairRequest,
    ) -> Result<LinkKeys, ProtocolError> {
        if request.protocol != PAIR_PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedProtocol);
        }
        request.validate_fields()?;
        if request.inviter_device_id != invite.inviter_device_id() {
            return Err(ProtocolError::PairingRejected);
        }
        request.verify_proof(invite.secret())?;
        if self.protocol != PAIR_PROTOCOL_VERSION
            || self.inviter_device_id != request.inviter_device_id
            || self.joiner_device_id != request.joiner_device_id
            || self.nonce != request.nonce
        {
            return Err(ProtocolError::PairingRejected);
        }
        validate_display_name(&self.inviter_device_name).map_err(|_| ProtocolError::PairingRejected)?;
        validate_platform_str(self.inviter_platform.as_str()).map_err(|_| ProtocolError::PairingRejected)?;
        let provided_auth =
            decode_base64url_fixed::<PAIR_NONCE_BYTES>(&self.auth, ProtocolError::PairingRejected)?;
        let transcript = pair_auth_transcript(
            PAIR_PROTOCOL_VERSION,
            &request.inviter_device_id,
            &self.inviter_device_name,
            self.inviter_platform.as_str(),
            &request.joiner_device_id,
            &request.nonce,
            &request.proof,
        )
        .map_err(|_| ProtocolError::PairingRejected)?;
        if !hmac_sha256_verify(invite.secret().as_bytes(), &transcript, &provided_auth) {
            return Err(ProtocolError::PairingRejected);
        }
        LinkKeys::derive(
            invite.secret(),
            &request.inviter_device_id,
            &request.joiner_device_id,
        )
    }

    pub fn to_json_string(&self) -> Result<String, ProtocolError> {
        serde_json::to_string(self).map_err(|_| ProtocolError::InternalError)
    }

    pub fn from_json_str(text: &str) -> Result<Self, ProtocolError> {
        serde_json::from_str(text).map_err(|_| ProtocolError::BadRequest)
    }
}

/// proof 输入字节串（UTF-8，无尾随换行）：
///
/// ```text
/// luma-v2/pair-proof
/// protocol=2
/// inviter=<inviterDeviceId>
/// joiner=<joinerDeviceId>
/// joinerName=<joinerDeviceName>
/// joinerPlatform=<joinerPlatform>
/// nonce=<base64url(nonce)>
/// ```
pub fn pair_proof_transcript(
    protocol: u32,
    inviter_device_id: &str,
    joiner_device_id: &str,
    joiner_device_name: &str,
    joiner_platform: &str,
    nonce: &str,
) -> Result<Vec<u8>, ProtocolError> {
    if protocol != PAIR_PROTOCOL_VERSION {
        return Err(ProtocolError::UnsupportedProtocol);
    }
    validate_device_id(inviter_device_id)?;
    validate_device_id(joiner_device_id)?;
    if inviter_device_id == joiner_device_id {
        return Err(ProtocolError::BadRequest);
    }
    validate_display_name(joiner_device_name)?;
    validate_platform_str(joiner_platform)?;
    let _ = decode_base64url_fixed::<PAIR_NONCE_BYTES>(nonce, ProtocolError::BadRequest)?;
    let text = format!(
        "luma-v2/pair-proof\nprotocol={}\ninviter={}\njoiner={}\njoinerName={}\njoinerPlatform={}\nnonce={}",
        protocol, inviter_device_id, joiner_device_id, joiner_device_name, joiner_platform, nonce
    );
    Ok(text.into_bytes())
}

/// 邀请方认证输入字节串（UTF-8，无尾随换行）：
///
/// ```text
/// luma-v2/pair-auth
/// protocol=2
/// inviter=<inviterDeviceId>
/// inviterName=<inviterDeviceName>
/// inviterPlatform=<inviterPlatform>
/// joiner=<joinerDeviceId>
/// nonce=<base64url(nonce)>
/// proof=<base64url(proof)>
/// ```
pub fn pair_auth_transcript(
    protocol: u32,
    inviter_device_id: &str,
    inviter_device_name: &str,
    inviter_platform: &str,
    joiner_device_id: &str,
    nonce: &str,
    proof: &str,
) -> Result<Vec<u8>, ProtocolError> {
    if protocol != PAIR_PROTOCOL_VERSION {
        return Err(ProtocolError::UnsupportedProtocol);
    }
    validate_device_id(inviter_device_id)?;
    validate_device_id(joiner_device_id)?;
    if inviter_device_id == joiner_device_id {
        return Err(ProtocolError::BadRequest);
    }
    validate_display_name(inviter_device_name)?;
    validate_platform_str(inviter_platform)?;
    let _ = decode_base64url_fixed::<PAIR_NONCE_BYTES>(nonce, ProtocolError::BadRequest)?;
    let _ = decode_base64url_fixed::<PAIR_NONCE_BYTES>(proof, ProtocolError::BadRequest)?;
    let text = format!(
        "luma-v2/pair-auth\nprotocol={}\ninviter={}\ninviterName={}\ninviterPlatform={}\njoiner={}\nnonce={}\nproof={}",
        protocol,
        inviter_device_id,
        inviter_device_name,
        inviter_platform,
        joiner_device_id,
        nonce,
        proof
    );
    Ok(text.into_bytes())
}

/// 邀请方配对会话：10 分钟过期、60 秒滑动窗口最多 5 次失败、成功一次即作废。
#[derive(Debug, Clone)]
pub struct PairingSession {
    invite: PairInvite,
    created_at: f64,
    used: bool,
    failures: Vec<f64>,
}

impl PairingSession {
    pub fn new(invite: PairInvite, created_at: f64) -> Self {
        Self {
            invite,
            created_at,
            used: false,
            failures: Vec::new(),
        }
    }

    pub fn invite(&self) -> &PairInvite {
        &self.invite
    }

    pub fn created_at(&self) -> f64 {
        self.created_at
    }

    /// 过期时刻：`created_at + 600s`；`now >= expires_at` 即过期。
    pub fn expires_at(&self) -> f64 {
        self.created_at + PAIR_SESSION_TTL_SECONDS
    }

    pub fn is_expired(&self, now: f64) -> bool {
        !(now < self.expires_at())
    }

    pub fn is_used(&self) -> bool {
        self.used
    }

    /// 当前窗口内（`now - 60s` 之后）记录的失败次数。
    pub fn failure_count(&self, now: f64) -> usize {
        self.failures
            .iter()
            .filter(|&&time| time > now - PAIR_FAILURE_WINDOW_SECONDS)
            .count()
    }

    /// 邀请方在成功配对后派生并保存该链路的长期材料（调用前应已通过
    /// [`PairingSession::accept`] 校验 proof；这里只校验邀请方 ID 与双方 ID 合法性）。
    pub fn derive_link_keys(&self, request: &PairRequest) -> Result<LinkKeys, ProtocolError> {
        request.validate_fields()?;
        if request.inviter_device_id != self.invite.inviter_device_id() {
            return Err(ProtocolError::PairingRejected);
        }
        LinkKeys::derive(
            self.invite.secret(),
            &request.inviter_device_id,
            &request.joiner_device_id,
        )
    }

    /// 处理配对请求：过期/已用/限速/proof 错误/邀请方不匹配均为 403
    /// `pairing_rejected`；字段格式错误为 400，协议版本错误为 426。
    /// 成功时消费会话并返回携带 `auth` 的响应。
    pub fn accept(
        &mut self,
        request: &PairRequest,
        inviter_device_name: &str,
        inviter_platform: Platform,
        now: f64,
    ) -> Result<PairResponse, ProtocolError> {
        if self.used {
            return Err(ProtocolError::PairingRejected);
        }
        if self.is_expired(now) {
            return Err(ProtocolError::PairingRejected);
        }
        self.failures
            .retain(|&time| time > now - PAIR_FAILURE_WINDOW_SECONDS);
        if self.failures.len() >= PAIR_MAX_FAILURES_PER_MINUTE {
            return Err(ProtocolError::PairingRejected);
        }
        if request.protocol != PAIR_PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedProtocol);
        }
        request.validate_fields()?;
        if request.inviter_device_id != self.invite.inviter_device_id() {
            self.failures.push(now);
            return Err(ProtocolError::PairingRejected);
        }
        if request.verify_proof(self.invite.secret()).is_err() {
            self.failures.push(now);
            return Err(ProtocolError::PairingRejected);
        }
        let response = PairResponse::create(
            &self.invite,
            request,
            inviter_device_name,
            inviter_platform,
        )?;
        self.used = true;
        Ok(response)
    }
}

fn percent_encode(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'.' | b'_' | b'~') {
            out.push(byte as char);
        } else {
            out.push('%');
            out.push(HEX[(byte >> 4) as usize] as char);
            out.push(HEX[(byte & 0x0f) as usize] as char);
        }
    }
    out
}

fn percent_decode(value: &str) -> Result<String, ProtocolError> {
    let bytes = value.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' {
            if index + 2 >= bytes.len() {
                return Err(ProtocolError::BadRequest);
            }
            let hi = hex_value(bytes[index + 1]).ok_or(ProtocolError::BadRequest)?;
            let lo = hex_value(bytes[index + 2]).ok_or(ProtocolError::BadRequest)?;
            out.push((hi << 4) | lo);
            index += 3;
        } else {
            out.push(bytes[index]);
            index += 1;
        }
    }
    String::from_utf8(out).map_err(|_| ProtocolError::BadRequest)
}

fn hex_value(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

/// 端口规范十进制：仅 ASCII 数字，无前导零（`0` 本身非法），范围 1..=65535。
fn parse_canonical_port(raw: &str) -> Result<u16, ProtocolError> {
    if raw.is_empty() || !raw.bytes().all(|byte| byte.is_ascii_digit()) {
        return Err(ProtocolError::BadRequest);
    }
    if raw.len() > 1 && raw.starts_with('0') {
        return Err(ProtocolError::BadRequest);
    }
    let port: u16 = raw.parse().map_err(|_| ProtocolError::BadRequest)?;
    if port == 0 {
        return Err(ProtocolError::BadRequest);
    }
    Ok(port)
}

impl fmt::Display for PairInvite {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.to_uri())
    }
}
