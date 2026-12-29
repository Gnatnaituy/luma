//! v2 HTTP 路由与请求目标（docs/sync-protocol-v2.md §7）。
//!
//! 所有 v2 路由只接受 `POST`；除 `/v2/pair` 外都要求 `Authorization` + AEAD。
//! 带查询串的路由只接受规范顺序与规范十进制/小写 UUID，请求目标原样进入 AAD。

use crate::error::ProtocolError;
use crate::util::is_canonical_uuid_lower;

pub const ROUTE_PAIR: &str = "/v2/pair";
pub const ROUTE_SYNC: &str = "/v2/sync";
pub const ROUTE_TRANSFER_ANNOUNCE: &str = "/v2/transfer/announce";
pub const ROUTE_TRANSFER_CHUNK: &str = "/v2/transfer/chunk";
pub const ROUTE_TRANSFER_FINISH: &str = "/v2/transfer/finish";

/// 请求目标（origin-form）最大字节数；超长直接 400。
pub use crate::limits::MAX_REQUEST_TARGET_BYTES as MAX_TARGET_BYTES;

/// 解析后的 v2 路由。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum V2Route {
    Pair,
    Sync,
    TransferAnnounce,
    TransferChunk { sid: String, seq: u64 },
    TransferFinish { sid: String },
}

impl V2Route {
    /// 路由路径（不含查询串）。
    pub fn path(&self) -> &'static str {
        match self {
            V2Route::Pair => ROUTE_PAIR,
            V2Route::Sync => ROUTE_SYNC,
            V2Route::TransferAnnounce => ROUTE_TRANSFER_ANNOUNCE,
            V2Route::TransferChunk { .. } => ROUTE_TRANSFER_CHUNK,
            V2Route::TransferFinish { .. } => ROUTE_TRANSFER_FINISH,
        }
    }

    /// 规范方法恒为 `POST`。
    pub const fn method(&self) -> &'static str {
        "POST"
    }

    /// 规范请求目标（chunk/finish 带规范查询串）。
    pub fn target(&self) -> String {
        match self {
            V2Route::Pair
            | V2Route::Sync
            | V2Route::TransferAnnounce => self.path().to_string(),
            V2Route::TransferChunk { sid, seq } => {
                format!("{}?sid={}&seq={}", ROUTE_TRANSFER_CHUNK, sid, seq)
            }
            V2Route::TransferFinish { sid } => {
                format!("{}?sid={}", ROUTE_TRANSFER_FINISH, sid)
            }
        }
    }

    /// `/v2/pair` 不使用 AEAD / Authorization；其余路由都使用。
    pub fn requires_aead(&self) -> bool {
        !matches!(self, V2Route::Pair)
    }

    /// 与 [`V2Route::requires_aead`] 相同：所有 AEAD 路由都要求方向凭据。
    pub fn requires_authorization(&self) -> bool {
        self.requires_aead()
    }
}

/// 构造规范 chunk 请求目标：`/v2/transfer/chunk?sid=<uuid>&seq=<n>`。
pub fn chunk_target(sid: &str, seq: u64) -> Result<String, ProtocolError> {
    if !is_canonical_uuid_lower(sid) {
        return Err(ProtocolError::BadRequest);
    }
    Ok(format!("{}?sid={}&seq={}", ROUTE_TRANSFER_CHUNK, sid, seq))
}

/// 构造规范 finish 请求目标：`/v2/transfer/finish?sid=<uuid>`。
pub fn finish_target(sid: &str) -> Result<String, ProtocolError> {
    if !is_canonical_uuid_lower(sid) {
        return Err(ProtocolError::BadRequest);
    }
    Ok(format!("{}?sid={}", ROUTE_TRANSFER_FINISH, sid))
}

fn parse_canonical_seq(raw: &str) -> Result<u64, ProtocolError> {
    if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return Err(ProtocolError::BadRequest);
    }
    if raw.len() > 1 && raw.starts_with('0') {
        return Err(ProtocolError::BadRequest);
    }
    raw.parse::<u64>().map_err(|_| ProtocolError::BadRequest)
}

fn parse_chunk_query(query: &str) -> Result<(String, u64), ProtocolError> {
    let mut parts = query.split('&');
    let sid_part = parts.next().ok_or(ProtocolError::BadRequest)?;
    let seq_part = parts.next().ok_or(ProtocolError::BadRequest)?;
    if parts.next().is_some() {
        return Err(ProtocolError::BadRequest);
    }
    let sid = sid_part
        .strip_prefix("sid=")
        .ok_or(ProtocolError::BadRequest)?;
    let seq_raw = seq_part
        .strip_prefix("seq=")
        .ok_or(ProtocolError::BadRequest)?;
    if !is_canonical_uuid_lower(sid) {
        return Err(ProtocolError::BadRequest);
    }
    let seq = parse_canonical_seq(seq_raw)?;
    Ok((sid.to_string(), seq))
}

fn parse_finish_query(query: &str) -> Result<String, ProtocolError> {
    let sid = query
        .strip_prefix("sid=")
        .ok_or(ProtocolError::BadRequest)?;
    if sid.contains('&') || !is_canonical_uuid_lower(sid) {
        return Err(ProtocolError::BadRequest);
    }
    Ok(sid.to_string())
}

/// 解析并校验 `(method, target)`。
///
/// 判定顺序：
/// 1. target 形状非法（空、过长、不以 `/` 开头、含空白/控制字符/`#`）→ 400 `bad_request`；
/// 2. 路径不属于 `/v2/*` 五个路由 → 404 `not_found`；
/// 3. 已知路径但方法不是 `POST` → 405 `method_not_allowed`；
/// 4. 查询串缺失/顺序错误/重复/参数非法 → 400 `bad_request`。
pub fn parse_v2_target(method: &str, target: &str) -> Result<V2Route, ProtocolError> {
    if target.is_empty() || target.len() > MAX_TARGET_BYTES {
        return Err(ProtocolError::BadRequest);
    }
    if !target.starts_with('/')
        || target.contains('#')
        || target.bytes().any(|b| b <= 0x20 || b == 0x7f)
    {
        return Err(ProtocolError::BadRequest);
    }
    let (path, query) = match target.split_once('?') {
        Some((path, query)) => (path, Some(query)),
        None => (target, None),
    };
    let known = matches!(
        path,
        ROUTE_PAIR
            | ROUTE_SYNC
            | ROUTE_TRANSFER_ANNOUNCE
            | ROUTE_TRANSFER_CHUNK
            | ROUTE_TRANSFER_FINISH
    );
    if !known {
        return Err(ProtocolError::NotFound);
    }
    if method != "POST" {
        return Err(ProtocolError::MethodNotAllowed);
    }
    match path {
        ROUTE_PAIR => {
            if query.is_some() {
                return Err(ProtocolError::BadRequest);
            }
            Ok(V2Route::Pair)
        }
        ROUTE_SYNC => {
            if query.is_some() {
                return Err(ProtocolError::BadRequest);
            }
            Ok(V2Route::Sync)
        }
        ROUTE_TRANSFER_ANNOUNCE => {
            if query.is_some() {
                return Err(ProtocolError::BadRequest);
            }
            Ok(V2Route::TransferAnnounce)
        }
        ROUTE_TRANSFER_CHUNK => {
            let query = query.ok_or(ProtocolError::BadRequest)?;
            let (sid, seq) = parse_chunk_query(query)?;
            Ok(V2Route::TransferChunk { sid, seq })
        }
        ROUTE_TRANSFER_FINISH => {
            let query = query.ok_or(ProtocolError::BadRequest)?;
            let sid = parse_finish_query(query)?;
            Ok(V2Route::TransferFinish { sid })
        }
        _ => Err(ProtocolError::NotFound),
    }
}
