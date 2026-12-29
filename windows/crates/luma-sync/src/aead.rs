//! AEAD 信封与 AAD 构造（docs/sync-protocol-v2.md §6）。
//!
//! 线格式：`{"nonce":"<base64url 12B>","ciphertext":"<base64url ct||tag>"}`。
//! 算法 AES-256-GCM；tag 16 字节，紧贴密文末尾。AAD 绑定协议域、方法、完整
//! 请求目标（含查询串）、发送方向与消息种类（request / response）。

use std::fmt;

use aes_gcm::aead::{Aead, Payload};
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use serde::{Deserialize, Serialize};

use crate::crypto::{AeadKey, Direction};
use crate::error::ProtocolError;
use crate::util::{
    base64url_decode, base64url_encode, decode_base64url_fixed, random_bytes,
};

/// AES-GCM nonce 字节数（96 位）。
pub const AEAD_NONCE_BYTES: usize = 12;
/// AES-GCM tag 字节数。
pub const AEAD_TAG_BYTES: usize = 16;
/// AAD 首行协议域标签。
pub const AAD_DOMAIN: &str = "luma-v2";
/// AAD 中允许的最大请求目标字节数（与路由层一致）。
pub const MAX_AAD_TARGET_BYTES: usize = crate::limits::MAX_REQUEST_TARGET_BYTES;

/// 消息种类（进入 AAD 最后一行）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MessageKind {
    Request,
    Response,
}

impl MessageKind {
    pub const fn as_str(self) -> &'static str {
        match self {
            MessageKind::Request => "request",
            MessageKind::Response => "response",
        }
    }
}

impl fmt::Display for MessageKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// 构造 AAD 字节串：
///
/// ```text
/// luma-v2 \n POST \n <request-target> \n <direction> \n <request|response>
/// ```
///
/// 无尾随换行。响应使用其所应答请求的方法与请求目标，方向为响应发送方方向，
/// 种类为 `response`。
pub fn build_aad(
    method: &str,
    target: &str,
    direction: Direction,
    kind: MessageKind,
) -> Result<Vec<u8>, ProtocolError> {
    if method != "POST" {
        return Err(ProtocolError::BadRequest);
    }
    if target.is_empty() || target.len() > MAX_AAD_TARGET_BYTES {
        return Err(ProtocolError::BadRequest);
    }
    if !target.starts_with("/v2/")
        || target.contains('#')
        || target.bytes().any(|b| b <= 0x20 || b == 0x7f)
    {
        return Err(ProtocolError::BadRequest);
    }
    let mut aad = Vec::with_capacity(
        AAD_DOMAIN.len() + method.len() + target.len() + direction.as_str().len() + kind.as_str().len() + 4,
    );
    aad.extend_from_slice(AAD_DOMAIN.as_bytes());
    aad.push(b'\n');
    aad.extend_from_slice(method.as_bytes());
    aad.push(b'\n');
    aad.extend_from_slice(target.as_bytes());
    aad.push(b'\n');
    aad.extend_from_slice(direction.as_str().as_bytes());
    aad.push(b'\n');
    aad.extend_from_slice(kind.as_str().as_bytes());
    Ok(aad)
}

/// AEAD 线信封 `{nonce, ciphertext}`；两字段均为无填充 base64url。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AeadEnvelope {
    pub nonce: String,
    pub ciphertext: String,
}

impl AeadEnvelope {
    /// 使用调用方提供的 12 字节 nonce 加密（仅用于确定性测试/黄金向量；线上必须用
    /// [`AeadEnvelope::encrypt_random`] 或自行保证 nonce 唯一）。
    pub fn encrypt(
        key: &AeadKey,
        nonce: [u8; AEAD_NONCE_BYTES],
        aad: &[u8],
        plaintext: &[u8],
    ) -> Result<Self, ProtocolError> {
        let cipher =
            Aes256Gcm::new_from_slice(key.as_bytes()).map_err(|_| ProtocolError::InternalError)?;
        let nonce_ref = Nonce::from_slice(&nonce);
        let ciphertext = cipher
            .encrypt(nonce_ref, Payload { msg: plaintext, aad })
            .map_err(|_| ProtocolError::InternalError)?;
        Ok(Self {
            nonce: base64url_encode(&nonce),
            ciphertext: base64url_encode(&ciphertext),
        })
    }

    /// 生成随机 96 位 nonce 并加密。每次请求/响应都必须调用本方法（nonce 不得重用）。
    pub fn encrypt_random(
        key: &AeadKey,
        aad: &[u8],
        plaintext: &[u8],
    ) -> Result<Self, ProtocolError> {
        let nonce = random_bytes::<AEAD_NONCE_BYTES>()?;
        Self::encrypt(key, nonce, aad, plaintext)
    }

    /// 解析 nonce（12 字节规范 base64url）。
    pub fn nonce_bytes(&self) -> Result<[u8; AEAD_NONCE_BYTES], ProtocolError> {
        decode_base64url_fixed::<AEAD_NONCE_BYTES>(&self.nonce, ProtocolError::BadEnvelope)
    }

    /// 解析密文（`ct||tag`，至少 16 字节）。
    pub fn ciphertext_bytes(&self) -> Result<Vec<u8>, ProtocolError> {
        let bytes = base64url_decode(&self.ciphertext).map_err(|_| ProtocolError::BadEnvelope)?;
        if bytes.len() < AEAD_TAG_BYTES {
            return Err(ProtocolError::BadEnvelope);
        }
        Ok(bytes)
    }

    /// 解密并验证 AAD；认证失败返回 `decrypt_failed`（400）。
    pub fn decrypt(&self, key: &AeadKey, aad: &[u8]) -> Result<Vec<u8>, ProtocolError> {
        let nonce = self.nonce_bytes()?;
        let ciphertext = self.ciphertext_bytes()?;
        let cipher =
            Aes256Gcm::new_from_slice(key.as_bytes()).map_err(|_| ProtocolError::InternalError)?;
        let nonce_ref = Nonce::from_slice(&nonce);
        cipher
            .decrypt(
                nonce_ref,
                Payload {
                    msg: ciphertext.as_slice(),
                    aad,
                },
            )
            .map_err(|_| ProtocolError::DecryptFailed)
    }

    /// 从 JSON 字节解析并先行校验字段形状（base64url / 长度）；形状错误返回
    /// `bad_envelope`（400），不触及密钥。
    pub fn decode_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        let envelope: AeadEnvelope =
            serde_json::from_slice(bytes).map_err(|_| ProtocolError::BadEnvelope)?;
        let _ = envelope.nonce_bytes()?;
        let _ = envelope.ciphertext_bytes()?;
        Ok(envelope)
    }

    /// 紧凑 JSON 线格式。
    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    /// 紧凑 JSON 字符串（便于日志/测试；不要记录密钥）。
    pub fn to_json_string(&self) -> Result<String, ProtocolError> {
        serde_json::to_string(self).map_err(|_| ProtocolError::InternalError)
    }
}
