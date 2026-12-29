//! 协议错误与 HTTP 映射（docs/sync-protocol-v2.md §7）。
//!
//! 所有非 2xx 响应均为明文 JSON `{"error":"<code>"}`；错误码字符串是稳定契约，
//! 不允许在不同平台实现之间改写或本地化。

use std::fmt;

/// 协议核心使用的封闭错误集合；每个变体对应唯一 HTTP 状态码与稳定错误码。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ProtocolError {
    /// 400 `bad_request`：JSON / 字段 / 目标 / 邀请格式非法。
    BadRequest,
    /// 400 `bad_envelope`：AEAD 信封 JSON、base64url、nonce 或密文长度非法。
    BadEnvelope,
    /// 400 `decrypt_failed`：AEAD 认证失败（密钥、AAD 或密文被篡改）。
    DecryptFailed,
    /// 400 `malformed_announce`：传输 announce 元数据非法。
    MalformedAnnounce,
    /// 400 `unknown_session`：传输会话不存在或已结束。
    UnknownSession,
    /// 400 `bad_chunk`：空块、超长块、乱序块或超出声明大小的块。
    BadChunk,
    /// 401 `unauthorized`：缺少/非法/不匹配的 Authorization 凭据，或未知链路。
    Unauthorized,
    /// 403 `pairing_rejected`：proof 错误、邀请方不匹配、会话过期/已用/限速。
    PairingRejected,
    /// 404 `not_found`：未知路由。
    NotFound,
    /// 405 `method_not_allowed`：已知路由但方法不是 POST。
    MethodNotAllowed,
    /// 410 `checksum_mismatch`：finish 时 SHA-256 或字节数不符。
    ChecksumMismatch,
    /// 413 `payload_too_large`：HTTP 请求体超过宿主上限。
    PayloadTooLarge,
    /// 426 `unsupported_protocol`：协议版本（配对或同步信封）不是 2。
    UnsupportedProtocol,
    /// 500 `internal_error`：随机源、加密或宿主内部失败。
    InternalError,
}

impl ProtocolError {
    /// 全部错误变体，按错误码表顺序排列，供一致性测试穷举。
    pub const ALL: [ProtocolError; 14] = [
        ProtocolError::BadRequest,
        ProtocolError::BadEnvelope,
        ProtocolError::DecryptFailed,
        ProtocolError::MalformedAnnounce,
        ProtocolError::UnknownSession,
        ProtocolError::BadChunk,
        ProtocolError::Unauthorized,
        ProtocolError::PairingRejected,
        ProtocolError::NotFound,
        ProtocolError::MethodNotAllowed,
        ProtocolError::ChecksumMismatch,
        ProtocolError::PayloadTooLarge,
        ProtocolError::UnsupportedProtocol,
        ProtocolError::InternalError,
    ];

    /// 规范稳定的 wire 错误码。
    pub const fn wire_code(self) -> &'static str {
        match self {
            ProtocolError::BadRequest => "bad_request",
            ProtocolError::BadEnvelope => "bad_envelope",
            ProtocolError::DecryptFailed => "decrypt_failed",
            ProtocolError::MalformedAnnounce => "malformed_announce",
            ProtocolError::UnknownSession => "unknown_session",
            ProtocolError::BadChunk => "bad_chunk",
            ProtocolError::Unauthorized => "unauthorized",
            ProtocolError::PairingRejected => "pairing_rejected",
            ProtocolError::NotFound => "not_found",
            ProtocolError::MethodNotAllowed => "method_not_allowed",
            ProtocolError::ChecksumMismatch => "checksum_mismatch",
            ProtocolError::PayloadTooLarge => "payload_too_large",
            ProtocolError::UnsupportedProtocol => "unsupported_protocol",
            ProtocolError::InternalError => "internal_error",
        }
    }

    /// 对应的 HTTP 状态码。
    pub const fn http_status(self) -> u16 {
        match self {
            ProtocolError::BadRequest
            | ProtocolError::BadEnvelope
            | ProtocolError::DecryptFailed
            | ProtocolError::MalformedAnnounce
            | ProtocolError::UnknownSession
            | ProtocolError::BadChunk => 400,
            ProtocolError::Unauthorized => 401,
            ProtocolError::PairingRejected => 403,
            ProtocolError::NotFound => 404,
            ProtocolError::MethodNotAllowed => 405,
            ProtocolError::ChecksumMismatch => 410,
            ProtocolError::PayloadTooLarge => 413,
            ProtocolError::UnsupportedProtocol => 426,
            ProtocolError::InternalError => 500,
        }
    }

    /// 明文错误响应体（紧凑 JSON，无尾随换行）。
    pub fn json_body(self) -> String {
        format!("{{\"error\":\"{}\"}}", self.wire_code())
    }
}

impl fmt::Display for ProtocolError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} ({})", self.wire_code(), self.http_status())
    }
}

impl std::error::Error for ProtocolError {}

/// 传输 announce 的稳定拒绝原因（`accepted=false` 时的 `reason`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TransferRejectReason {
    /// 接收开关关闭。
    ReceivingDisabled,
    /// `size > 4 GiB`。
    SizeOutOfRange,
    /// 可用磁盘空间不足。
    NotEnoughSpace,
    /// 无法在接收目录创建 `.tmp-<id>`。
    CannotCreateTemp,
}

impl TransferRejectReason {
    pub const ALL: [TransferRejectReason; 4] = [
        TransferRejectReason::ReceivingDisabled,
        TransferRejectReason::SizeOutOfRange,
        TransferRejectReason::NotEnoughSpace,
        TransferRejectReason::CannotCreateTemp,
    ];

    pub const fn as_str(self) -> &'static str {
        match self {
            TransferRejectReason::ReceivingDisabled => "receiving_disabled",
            TransferRejectReason::SizeOutOfRange => "size_out_of_range",
            TransferRejectReason::NotEnoughSpace => "not_enough_space",
            TransferRejectReason::CannotCreateTemp => "cannot_create_temp",
        }
    }
}

impl fmt::Display for TransferRejectReason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}
