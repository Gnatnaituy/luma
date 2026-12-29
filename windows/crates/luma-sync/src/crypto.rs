//! 配对秘密、HKDF 密钥派生、方向密钥与 `Authorization` 头格式
//! （docs/sync-protocol-v2.md §5）。
//!
//! 派生总览（所有标签均为 UTF-8 字节串，HKDF-SHA256，输出 32 字节）：
//!
//! ```text
//! low, high      = min(deviceA, deviceB), max(deviceA, deviceB)   # 码点字典序
//! link_salt      = "luma-pair-v2:" || low || ":" || high
//! pair_key       = HKDF(ikm = pairing_secret, salt = link_salt, info = "luma-v2/pair-key")
//! auth_low→high  = HKDF(ikm = pair_key, salt = link_salt, info = "luma-v2/auth/low-to-high")
//! auth_high→low  = HKDF(ikm = pair_key, salt = link_salt, info = "luma-v2/auth/high-to-low")
//! aead_low→high  = HKDF(ikm = pair_key, salt = link_salt, info = "luma-v2/aead/low-to-high")
//! aead_high→low  = HKDF(ikm = pair_key, salt = link_salt, info = "luma-v2/aead/high-to-low")
//! ```

use std::fmt;

use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use sha2::Sha256;
use subtle::ConstantTimeEq;
use zeroize::{Zeroize, ZeroizeOnDrop};

use crate::error::ProtocolError;
use crate::util::{
    base64url_encode, decode_base64url_fixed, random_bytes, validate_device_id,
};

/// HKDF salt 前缀；完整 salt 为 `luma-pair-v2:<lowDeviceId>:<highDeviceId>`。
pub const HKDF_SALT_PREFIX: &str = "luma-pair-v2";
/// 长期 pair key 的 HKDF info 标签。
pub const PAIR_KEY_INFO: &str = "luma-v2/pair-key";
/// low → high 方向认证凭据的 HKDF info 标签。
pub const AUTH_LOW_TO_HIGH_INFO: &str = "luma-v2/auth/low-to-high";
/// high → low 方向认证凭据的 HKDF info 标签。
pub const AUTH_HIGH_TO_LOW_INFO: &str = "luma-v2/auth/high-to-low";
/// low → high 方向 AEAD 密钥的 HKDF info 标签。
pub const AEAD_LOW_TO_HIGH_INFO: &str = "luma-v2/aead/low-to-high";
/// high → low 方向 AEAD 密钥的 HKDF info 标签。
pub const AEAD_HIGH_TO_LOW_INFO: &str = "luma-v2/aead/high-to-low";

/// `Authorization` 认证方案名；发射时固定为 `Luma2`。
pub const AUTHORIZATION_SCHEME: &str = "Luma2";

/// 方向：按双方设备 ID 的码点字典序定义，与谁是邀请方/连接发起方无关。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Direction {
    /// ID 较小的一端 → ID 较大的一端。
    LowToHigh,
    /// ID 较大的一端 → ID 较小的一端。
    HighToLow,
}

impl Direction {
    pub const fn as_str(self) -> &'static str {
        match self {
            Direction::LowToHigh => "low-to-high",
            Direction::HighToLow => "high-to-low",
        }
    }

    /// 反向（用于请求对应的响应）。
    pub const fn reverse(self) -> Self {
        match self {
            Direction::LowToHigh => Direction::HighToLow,
            Direction::HighToLow => Direction::LowToHigh,
        }
    }

    /// 给定有序的 low/high 设备 ID 与发送方，得到其出站方向。
    pub fn for_sender(
        low_device_id: &str,
        high_device_id: &str,
        sender_device_id: &str,
    ) -> Result<Self, ProtocolError> {
        validate_device_id(low_device_id)?;
        validate_device_id(high_device_id)?;
        if low_device_id >= high_device_id {
            return Err(ProtocolError::BadRequest);
        }
        if sender_device_id == low_device_id {
            Ok(Direction::LowToHigh)
        } else if sender_device_id == high_device_id {
            Ok(Direction::HighToLow)
        } else {
            Err(ProtocolError::Unauthorized)
        }
    }
}

macro_rules! secret_key {
    ($name:ident) => {
        /// 32 字节密钥材料；Debug 脱敏，Drop 时清零。
        #[derive(Clone, Zeroize, ZeroizeOnDrop)]
        pub struct $name([u8; 32]);

        impl $name {
            pub const LEN: usize = 32;

            pub fn from_bytes(bytes: [u8; 32]) -> Self {
                Self(bytes)
            }

            pub fn from_slice(bytes: &[u8]) -> Result<Self, ProtocolError> {
                if bytes.len() != 32 {
                    return Err(ProtocolError::BadRequest);
                }
                let mut out = [0u8; 32];
                out.copy_from_slice(bytes);
                Ok(Self(out))
            }

            pub fn from_base64url(text: &str) -> Result<Self, ProtocolError> {
                let bytes = decode_base64url_fixed::<32>(text, ProtocolError::BadRequest)?;
                Ok(Self(bytes))
            }

            pub fn as_bytes(&self) -> &[u8; 32] {
                &self.0
            }

            pub fn to_base64url(&self) -> String {
                base64url_encode(&self.0)
            }

            pub fn to_hex(&self) -> String {
                crate::util::hex_lower_encode(&self.0)
            }
        }

        impl fmt::Debug for $name {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                write!(f, concat!(stringify!($name), "(<redacted>)"))
            }
        }

        impl PartialEq for $name {
            fn eq(&self, other: &Self) -> bool {
                bool::from(self.0.ct_eq(&other.0))
            }
        }

        impl Eq for $name {}
    };
}

secret_key!(PairingSecret);
secret_key!(PairKey);
secret_key!(AuthCredential);
secret_key!(AeadKey);

impl PairingSecret {
    /// 生成 32 字节邀请秘密（操作系统 CSPRNG）。
    pub fn generate() -> Result<Self, ProtocolError> {
        Ok(Self(random_bytes::<32>()?))
    }
}

/// 规范化并排序两个设备 ID，返回 `(low, high)`。
fn ordered_ids<'a>(
    device_a: &'a str,
    device_b: &'a str,
) -> Result<(&'a str, &'a str), ProtocolError> {
    validate_device_id(device_a)?;
    validate_device_id(device_b)?;
    if device_a == device_b {
        return Err(ProtocolError::BadRequest);
    }
    if device_a < device_b {
        Ok((device_a, device_b))
    } else {
        Ok((device_b, device_a))
    }
}

/// 计算链路 HKDF salt：`luma-pair-v2:<low>:<high>`。
pub fn link_salt(device_a: &str, device_b: &str) -> Result<String, ProtocolError> {
    let (low, high) = ordered_ids(device_a, device_b)?;
    Ok(format!("{}:{}:{}", HKDF_SALT_PREFIX, low, high))
}

/// HKDF-SHA256 单次展开 32 字节（RFC 5869）。
pub fn hkdf_sha256_32(
    input_key_material: &[u8],
    salt: &[u8],
    info: &[u8],
) -> Result<[u8; 32], ProtocolError> {
    let hkdf = Hkdf::<Sha256>::new(Some(salt), input_key_material);
    let mut out = [0u8; 32];
    hkdf.expand(info, &mut out)
        .map_err(|_| ProtocolError::InternalError)?;
    Ok(out)
}

/// HMAC-SHA256。
pub fn hmac_sha256(key: &[u8], message: &[u8]) -> Result<[u8; 32], ProtocolError> {
    type HmacSha256 = Hmac<Sha256>;
    let mut mac = HmacSha256::new_from_slice(key).map_err(|_| ProtocolError::InternalError)?;
    mac.update(message);
    let tag = mac.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&tag);
    Ok(out)
}

/// 常量时间校验 HMAC-SHA256。
pub fn hmac_sha256_verify(key: &[u8], message: &[u8], expected: &[u8]) -> bool {
    type HmacSha256 = Hmac<Sha256>;
    let Ok(mut mac) = HmacSha256::new_from_slice(key) else {
        return false;
    };
    mac.update(message);
    mac.verify_slice(expected).is_ok()
}

/// 一条已配对链路的全部长期材料（pair key + 两个方向 × 认证/AEAD）。
#[derive(Debug, Clone)]
pub struct LinkKeys {
    pub low_device_id: String,
    pub high_device_id: String,
    pub pair_key: PairKey,
    pub auth_low_to_high: AuthCredential,
    pub auth_high_to_low: AuthCredential,
    pub aead_low_to_high: AeadKey,
    pub aead_high_to_low: AeadKey,
}

impl LinkKeys {
    /// 由邀请秘密与双方 `deviceId` 派生全部长期材料。两个设备 ID 顺序任意，
    /// 内部按码点字典序决定 low/high；非法 UUID 或同一设备返回 `bad_request`。
    pub fn derive(
        secret: &PairingSecret,
        device_a: &str,
        device_b: &str,
    ) -> Result<Self, ProtocolError> {
        let (low, high) = ordered_ids(device_a, device_b)?;
        let salt = format!("{}:{}:{}", HKDF_SALT_PREFIX, low, high);
        let salt_bytes = salt.as_bytes();

        let pair_key_bytes = hkdf_sha256_32(secret.as_bytes(), salt_bytes, PAIR_KEY_INFO.as_bytes())?;
        let pair_key = PairKey::from_bytes(pair_key_bytes);

        let auth_low_to_high = AuthCredential::from_bytes(hkdf_sha256_32(
            pair_key.as_bytes(),
            salt_bytes,
            AUTH_LOW_TO_HIGH_INFO.as_bytes(),
        )?);
        let auth_high_to_low = AuthCredential::from_bytes(hkdf_sha256_32(
            pair_key.as_bytes(),
            salt_bytes,
            AUTH_HIGH_TO_LOW_INFO.as_bytes(),
        )?);
        let aead_low_to_high = AeadKey::from_bytes(hkdf_sha256_32(
            pair_key.as_bytes(),
            salt_bytes,
            AEAD_LOW_TO_HIGH_INFO.as_bytes(),
        )?);
        let aead_high_to_low = AeadKey::from_bytes(hkdf_sha256_32(
            pair_key.as_bytes(),
            salt_bytes,
            AEAD_HIGH_TO_LOW_INFO.as_bytes(),
        )?);

        Ok(Self {
            low_device_id: low.to_string(),
            high_device_id: high.to_string(),
            pair_key,
            auth_low_to_high,
            auth_high_to_low,
            aead_low_to_high,
            aead_high_to_low,
        })
    }

    /// 指定发送方向的认证凭据。
    pub fn auth_for(&self, direction: Direction) -> &AuthCredential {
        match direction {
            Direction::LowToHigh => &self.auth_low_to_high,
            Direction::HighToLow => &self.auth_high_to_low,
        }
    }

    /// 指定发送方向的 AEAD 密钥。
    pub fn aead_for(&self, direction: Direction) -> &AeadKey {
        match direction {
            Direction::LowToHigh => &self.aead_low_to_high,
            Direction::HighToLow => &self.aead_high_to_low,
        }
    }

    /// 由发送方设备 ID 得到出站方向。
    pub fn direction_for_sender(&self, sender_device_id: &str) -> Result<Direction, ProtocolError> {
        Direction::for_sender(
            &self.low_device_id,
            &self.high_device_id,
            sender_device_id,
        )
    }

    /// 链路对端设备 ID。
    pub fn other_device_id(&self, my_device_id: &str) -> Result<String, ProtocolError> {
        if my_device_id == self.low_device_id {
            Ok(self.high_device_id.clone())
        } else if my_device_id == self.high_device_id {
            Ok(self.low_device_id.clone())
        } else {
            Err(ProtocolError::BadRequest)
        }
    }

    /// 生成该发送方出站请求/响应用的 `Authorization` 头值（不含头名）。
    pub fn authorization_header(&self, sender_device_id: &str) -> Result<String, ProtocolError> {
        let direction = self.direction_for_sender(sender_device_id)?;
        Ok(format_authorization_header(self.auth_for(direction)))
    }

    /// 校验某个发送方（已由链路查找确定）的 `Authorization` 头值。
    pub fn verify_authorization_header(
        &self,
        sender_device_id: &str,
        header_value: &str,
    ) -> Result<(), ProtocolError> {
        let direction = self
            .direction_for_sender(sender_device_id)
            .map_err(|_| ProtocolError::Unauthorized)?;
        verify_authorization_header(header_value, self.auth_for(direction))
    }
}

/// 生成 `Authorization` 头值：`Luma2 <base64url(32B credential)>`。
pub fn format_authorization_header(credential: &AuthCredential) -> String {
    format!("{} {}", AUTHORIZATION_SCHEME, credential.to_base64url())
}

/// 解析 `Authorization` 头值（不含头名）。
///
/// 方案名按 HTTP 语义大小写不敏感，凭据必须是规范的 43 字符无填充 base64url 且
/// 解码为 32 字节；任何失败都返回 `unauthorized`（401）。
pub fn parse_authorization_header(header_value: &str) -> Result<AuthCredential, ProtocolError> {
    let trimmed = header_value.trim();
    let mut parts = trimmed.split_whitespace();
    let Some(scheme) = parts.next() else {
        return Err(ProtocolError::Unauthorized);
    };
    let Some(value) = parts.next() else {
        return Err(ProtocolError::Unauthorized);
    };
    if parts.next().is_some() {
        return Err(ProtocolError::Unauthorized);
    }
    if !scheme.eq_ignore_ascii_case(AUTHORIZATION_SCHEME) {
        return Err(ProtocolError::Unauthorized);
    }
    AuthCredential::from_base64url(value).map_err(|_| ProtocolError::Unauthorized)
}

/// 常量时间校验 `Authorization` 头值是否等于期望凭据。
pub fn verify_authorization_header(
    header_value: &str,
    expected: &AuthCredential,
) -> Result<(), ProtocolError> {
    let provided = parse_authorization_header(header_value)?;
    if bool::from(provided.as_bytes().ct_eq(expected.as_bytes())) {
        Ok(())
    } else {
        Err(ProtocolError::Unauthorized)
    }
}
