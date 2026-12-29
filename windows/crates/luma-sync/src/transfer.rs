//! 文件/文本传输 v2：消息 DTO、chunk 序号状态机、SHA-256、Windows 接收命名
//! （docs/sync-protocol-v2.md §9）。

use std::collections::{HashMap, HashSet};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::{ProtocolError, TransferRejectReason};
use crate::util::{hex_lower_encode, is_canonical_uuid_lower, is_lowercase_sha256_hex};

/// 单文件/单文本上限：4 GiB（字节）。
pub const MAX_TRANSFER_BYTES: u64 = 4 * 1024 * 1024 * 1024;
/// 单块上限：1 MiB（字节）。
pub const MAX_CHUNK_BYTES: usize = 1024 * 1024;
/// 净化后文件名上限：180 个 Unicode 码点。
pub const MAX_NAME_CODE_POINTS: usize = 180;
/// announce `name` 原始 UTF-8 字节上限。
pub const MAX_ANNOUNCE_NAME_BYTES: usize = 1024;
/// announce `mime` UTF-8 字节上限。
pub const MAX_MIME_BYTES: usize = 255;
/// 会话临时文件名前缀：`.tmp-<id>`。
pub const TEMPORARY_PREFIX: &str = ".tmp-";
/// 残留 `.tmp-*` 清理阈值：24 小时（秒）。
pub const STALE_TEMPORARY_RETENTION_SECONDS: u64 = 24 * 3600;
/// Windows 传统 `MAX_PATH`（含结尾 NUL，UTF-16 码元）。
pub const WINDOWS_MAX_PATH_UTF16_UNITS: usize = 260;

/// 传输种类。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum TransferKind {
    File,
    Text,
}

/// announce 明文体 `{id, kind, name, size, mime, sha256}`。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TransferAnnounce {
    /// 传输 id：小写 UUID；也是会话 id 与 `.tmp-<id>` 后缀。
    pub id: String,
    pub kind: TransferKind,
    /// 展示标题；file 为文件名，text 为标题（可为空）。
    pub name: String,
    /// 内容字节数（整数，0..=4 GiB）；text 为 UTF-8 字节数。
    pub size: u64,
    /// MIME 提示，可为空；接收端不得据此执行内容。
    pub mime: String,
    /// 内容 SHA-256，64 位小写十六进制。
    pub sha256: String,
}

impl TransferAnnounce {
    /// 基本格式校验（不含 4 GiB 上限；超过上限是 `accepted=false` 的
    /// `size_out_of_range` 而不是 malformed）。
    pub fn validate(&self) -> Result<(), ProtocolError> {
        if !is_canonical_uuid_lower(&self.id) {
            return Err(ProtocolError::MalformedAnnounce);
        }
        if self.name.len() > MAX_ANNOUNCE_NAME_BYTES || self.mime.len() > MAX_MIME_BYTES {
            return Err(ProtocolError::MalformedAnnounce);
        }
        if !is_lowercase_sha256_hex(&self.sha256) {
            return Err(ProtocolError::MalformedAnnounce);
        }
        Ok(())
    }

    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    /// 解析并校验；任何格式问题都返回 400 `malformed_announce`。
    pub fn decode_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        let announce: Self =
            serde_json::from_slice(bytes).map_err(|_| ProtocolError::MalformedAnnounce)?;
        announce.validate()?;
        Ok(announce)
    }
}

/// announce 响应 `{accepted, reason?}`；`accepted=true` 时省略 `reason`。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferAnnounceResponse {
    pub accepted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

impl TransferAnnounceResponse {
    pub fn accepted() -> Self {
        Self {
            accepted: true,
            reason: None,
        }
    }

    pub fn rejected(reason: TransferRejectReason) -> Self {
        Self {
            accepted: false,
            reason: Some(reason.as_str().to_string()),
        }
    }

    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    pub fn decode_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        serde_json::from_slice(bytes).map_err(|_| ProtocolError::BadRequest)
    }
}

/// chunk 成功响应 `{"ok":true}`。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferOkResponse {
    pub ok: bool,
}

impl TransferOkResponse {
    pub fn ok() -> Self {
        Self { ok: true }
    }

    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }
}

/// finish 请求明文体：固定空对象 `{}`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct TransferFinishRequest {}

impl TransferFinishRequest {
    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    pub fn decode_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        let request: Self = serde_json::from_slice(bytes).map_err(|_| ProtocolError::BadRequest)?;
        Ok(request)
    }
}

/// finish 成功响应 `{ok, path}`；`path` 为接收端本地路径，仅用于展示。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferFinishResponse {
    pub ok: bool,
    pub path: String,
}

impl TransferFinishResponse {
    pub fn new(path: impl Into<String>) -> Self {
        Self {
            ok: true,
            path: path.into(),
        }
    }

    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    pub fn decode_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        serde_json::from_slice(bytes).map_err(|_| ProtocolError::BadRequest)
    }
}

/// 流式 SHA-256，完成时输出小写十六进制。
#[derive(Debug, Clone, Default)]
pub struct Sha256Hasher(Sha256);

impl Sha256Hasher {
    pub fn new() -> Self {
        Self(Sha256::new())
    }

    pub fn update(&mut self, data: &[u8]) {
        self.0.update(data);
    }

    pub fn finalize_hex(self) -> String {
        hex_lower_encode(&self.0.finalize())
    }
}

/// 一次性 SHA-256 小写十六进制。
pub fn sha256_hex(data: &[u8]) -> String {
    hex_lower_encode(&Sha256::digest(data))
}

/// 残留临时文件是否超过 24 小时清理阈值（严格大于）。
pub fn is_stale_temporary(age_seconds: u64) -> bool {
    age_seconds > STALE_TEMPORARY_RETENTION_SECONDS
}

/// 接收策略（纯逻辑注入；真实磁盘容量/创建临时文件由宿主在调用前后实现）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReceivePolicy {
    pub receiving_enabled: bool,
    /// `Some(n)` 表示可用字节数；`None` 表示跳过磁盘余量检查。
    pub available_bytes: Option<u64>,
    /// 是否可在接收目录创建 `.tmp-<id>`。
    pub can_create_temporary: bool,
}

impl ReceivePolicy {
    /// 接收开关打开、可建临时文件，可选可用字节数。
    pub fn enabled(available_bytes: Option<u64>) -> Self {
        Self {
            receiving_enabled: true,
            available_bytes,
            can_create_temporary: true,
        }
    }
}

impl Default for ReceivePolicy {
    fn default() -> Self {
        Self {
            receiving_enabled: false,
            available_bytes: None,
            can_create_temporary: true,
        }
    }
}

/// announce 的结果：接受或带稳定原因的拒绝。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AnnounceOutcome {
    Accepted,
    Rejected(TransferRejectReason),
}

impl AnnounceOutcome {
    pub fn is_accepted(&self) -> bool {
        matches!(self, AnnounceOutcome::Accepted)
    }

    pub fn to_response(&self) -> TransferAnnounceResponse {
        match self {
            AnnounceOutcome::Accepted => TransferAnnounceResponse::accepted(),
            AnnounceOutcome::Rejected(reason) => TransferAnnounceResponse::rejected(*reason),
        }
    }
}

/// chunk 的结果。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChunkOutcome {
    /// 已写入，或写满 `size` 后按协议忽略的多余 chunk。
    Ok,
    /// 空块/超长/乱序/超过声明大小：400 `bad_chunk`，会话作废。
    BadChunk,
    /// 会话不存在：400 `unknown_session`。
    UnknownSession,
}

/// finish 的结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FinishOutcome {
    /// 校验通过；会话已结束，返回原始 announce 元数据。
    Completed { metadata: TransferAnnounce },
    /// SHA-256 或字节数不符：410 `checksum_mismatch`，会话作废。
    ChecksumMismatch,
    /// 会话不存在：400 `unknown_session`。
    UnknownSession,
}

impl FinishOutcome {
    pub fn status_str(&self) -> &'static str {
        match self {
            FinishOutcome::Completed { .. } => "completed",
            FinishOutcome::ChecksumMismatch => "checksum_mismatch",
            FinishOutcome::UnknownSession => "unknown_session",
        }
    }
}

#[derive(Debug)]
struct ReceiveSession {
    metadata: TransferAnnounce,
    hasher: Sha256Hasher,
    written_bytes: u64,
    next_seq: u64,
}

/// 接收端会话状态机（纯逻辑，不触碰文件系统）。
///
/// - announce：合法格式 → 4 GiB 上限 → 进行中同 id 幂等 → 接收开关 → 磁盘余量 →
///   临时文件创建能力；成功后记录会话（已写 0、下一序号 0）。
/// - chunk：未知 sid → `unknown_session`；空块或 >1 MiB → 作废；已写满 `size`
///   后忽略多余 chunk（即使 seq 不连续）；否则要求 seq == next_seq 且不超过剩余
///   字节数，写入并推进序号；任何违规都作废会话。
/// - finish：移除会话并核对字节数与 SHA-256；不符 → `checksum_mismatch`。
#[derive(Debug, Default)]
pub struct TransferReceiveState {
    sessions: HashMap<String, ReceiveSession>,
}

impl TransferReceiveState {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn announce(
        &mut self,
        metadata: TransferAnnounce,
        policy: ReceivePolicy,
    ) -> Result<AnnounceOutcome, ProtocolError> {
        metadata.validate()?;
        if metadata.size > MAX_TRANSFER_BYTES {
            return Ok(AnnounceOutcome::Rejected(TransferRejectReason::SizeOutOfRange));
        }
        if self.sessions.contains_key(&metadata.id) {
            return Ok(AnnounceOutcome::Accepted);
        }
        if !policy.receiving_enabled {
            return Ok(AnnounceOutcome::Rejected(TransferRejectReason::ReceivingDisabled));
        }
        if let Some(available) = policy.available_bytes {
            if metadata.size > available {
                return Ok(AnnounceOutcome::Rejected(TransferRejectReason::NotEnoughSpace));
            }
        }
        if !policy.can_create_temporary {
            return Ok(AnnounceOutcome::Rejected(TransferRejectReason::CannotCreateTemp));
        }
        self.sessions.insert(
            metadata.id.clone(),
            ReceiveSession {
                metadata,
                hasher: Sha256Hasher::new(),
                written_bytes: 0,
                next_seq: 0,
            },
        );
        Ok(AnnounceOutcome::Accepted)
    }

    pub fn chunk(&mut self, sid: &str, seq: u64, data: &[u8]) -> ChunkOutcome {
        let Some(session) = self.sessions.get(sid) else {
            return ChunkOutcome::UnknownSession;
        };
        if data.is_empty() || data.len() > MAX_CHUNK_BYTES {
            self.sessions.remove(sid);
            return ChunkOutcome::BadChunk;
        }
        let full = session.written_bytes >= session.metadata.size;
        if full {
            return ChunkOutcome::Ok;
        }
        let seq_ok = seq == session.next_seq;
        let fits = data.len() as u64 <= session.metadata.size - session.written_bytes;
        if !seq_ok || !fits {
            self.sessions.remove(sid);
            return ChunkOutcome::BadChunk;
        }
        if let Some(session) = self.sessions.get_mut(sid) {
            session.hasher.update(data);
            session.written_bytes += data.len() as u64;
            session.next_seq = session.next_seq.saturating_add(1);
        }
        ChunkOutcome::Ok
    }

    pub fn finish(&mut self, sid: &str) -> FinishOutcome {
        let Some(session) = self.sessions.remove(sid) else {
            return FinishOutcome::UnknownSession;
        };
        let digest = session.hasher.finalize_hex();
        if session.written_bytes != session.metadata.size || digest != session.metadata.sha256 {
            return FinishOutcome::ChecksumMismatch;
        }
        FinishOutcome::Completed {
            metadata: session.metadata,
        }
    }

    /// 主动作废会话（宿主写盘失败或超时清理时调用）。
    pub fn abandon(&mut self, sid: &str) -> bool {
        self.sessions.remove(sid).is_some()
    }

    /// 当前活跃会话数。
    pub fn active_session_count(&self) -> usize {
        self.sessions.len()
    }

    /// 会话进度 `(written_bytes, next_seq)`。
    pub fn session_progress(&self, sid: &str) -> Option<(u64, u64)> {
        self.sessions
            .get(sid)
            .map(|session| (session.written_bytes, session.next_seq))
    }
}

// MARK: - Windows 接收文件命名

/// 按 Windows 规则净化单个文件名（纯函数，保留 Unicode）：
/// 1. 把 `< > : " / \ | ? *` 替换为 `-`（含 NTFS ADS 冒号与路径分隔符）；
/// 2. 丢弃控制字符（Unicode Cc，含 C0/DEL/C1）与 U+2028/U+2029；
/// 3. 去首尾空白、去结尾的点与空白；
/// 4. 空名回退 `unnamed`；
/// 5. 截断到 180 个 Unicode 码点，再次去结尾点/空白；
/// 6. 命中 Windows 保留名（见 [`is_reserved_windows_name`]）时前缀 `_`；
/// 7. 最终非空且不超过 180 个码点。
pub fn sanitize_windows_file_name(raw: &str) -> String {
    let mut cleaned = String::with_capacity(raw.len());
    for character in raw.chars() {
        if character.is_control() || character == '\u{2028}' || character == '\u{2029}' {
            continue;
        }
        let mapped = match character {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '-',
            other => other,
        };
        cleaned.push(mapped);
    }
    let trimmed = cleaned.trim();
    let trimmed = trimmed.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
    if trimmed.is_empty() {
        return "unnamed".to_string();
    }
    let truncated = truncate_code_points(trimmed, MAX_NAME_CODE_POINTS);
    let truncated = truncated.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
    if truncated.is_empty() {
        return "unnamed".to_string();
    }
    let mut name = truncated.to_string();
    if is_reserved_windows_name(&name) {
        let prefixed = format!("_{}", name);
        let cut = truncate_code_points(&prefixed, MAX_NAME_CODE_POINTS);
        let cut = cut.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
        name = if cut.is_empty() {
            "unnamed".to_string()
        } else {
            cut.to_string()
        };
    }
    name
}

/// Windows 保留设备名判断（大小写不敏感；只看第一个 `.` 之前的基名，并忽略
/// 基名末尾的空格）：
/// `CON`、`PRN`、`AUX`、`NUL`、`CONIN$`、`CONOUT$`、`COM1`..`COM9`、`LPT1`..`LPT9`，
/// 以及上标数字形式 `COM¹`/`COM²`/`COM³`、`LPT¹`/`LPT²`/`LPT³`。
pub fn is_reserved_windows_name(name: &str) -> bool {
    let base = name.split('.').next().unwrap_or("");
    let base = base.trim_end_matches(|c: char| c == ' ' || c == '.');
    let upper = base.to_ascii_uppercase();
    if matches!(
        upper.as_str(),
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
    ) {
        return true;
    }
    let rest = if let Some(rest) = upper.strip_prefix("COM") {
        rest
    } else if let Some(rest) = upper.strip_prefix("LPT") {
        rest
    } else {
        return false;
    };
    matches!(
        rest,
        "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
    )
}

/// 最终落盘名（协议 §9.3）：
/// - `file`：净化后的文件名；
/// - `text`：净化后的标题，若没有扩展名则追加 `.txt`（已有扩展名保留），
///   总长度仍不超过 180 个码点。
pub fn destination_file_name(announce: &TransferAnnounce) -> String {
    let sanitized = sanitize_windows_file_name(&announce.name);
    if announce.kind == TransferKind::File || has_extension(&sanitized) {
        return sanitized;
    }
    let suffix = ".txt";
    let max_stem = MAX_NAME_CODE_POINTS.saturating_sub(suffix.chars().count());
    let stem = truncate_code_points(&sanitized, max_stem);
    let stem = stem.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
    let stem = if stem.is_empty() { "unnamed" } else { stem };
    format!("{}{}", stem, suffix)
}

/// 目标目录内去重（大小写不敏感）：
/// `name → name (2) → name (3)…`；带扩展名时保留扩展名（`stem (n).ext`），
/// 无扩展名（含仅以 `.` 开头、或以 `.` 结尾）时追加在整体后。
/// 比较使用 Unicode 小写映射；生成的候选名不超过 180 个码点。
pub fn deduplicate_windows_file_name(existing: &[String], candidate: &str) -> String {
    let taken: HashSet<String> = existing.iter().map(|name| name.to_lowercase()).collect();
    if !taken.contains(&candidate.to_lowercase()) {
        return candidate.to_string();
    }
    let (stem, extension) = split_extension(candidate);
    let max_attempts = taken.len().saturating_add(1);
    let mut last = candidate.to_string();
    for index in 2..=(max_attempts as u64 + 1) {
        let suffix = match extension {
            Some(ext) => format!(" ({index}).{ext}"),
            None => format!(" ({index})"),
        };
        let suffix_len = suffix.chars().count();
        let budget = MAX_NAME_CODE_POINTS.saturating_sub(suffix_len);
        let cut_stem = truncate_code_points(stem, budget);
        let trimmed_stem = cut_stem.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
        let mut candidate_name = if trimmed_stem.is_empty() {
            let full = format!("{stem}{suffix}");
            let cut = truncate_code_points(&full, MAX_NAME_CODE_POINTS);
            cut.trim_end_matches(|c: char| c == '.' || c.is_whitespace())
                .to_string()
        } else {
            format!("{trimmed_stem}{suffix}")
        };
        if candidate_name.is_empty() {
            candidate_name = "unnamed".to_string();
        }
        if !taken.contains(&candidate_name.to_lowercase()) {
            return candidate_name;
        }
        last = candidate_name;
    }
    last
}

/// 完整 Windows 路径占用的 UTF-16 码元数（含分隔符与结尾 NUL）。
pub fn windows_path_utf16_units(directory: &str, file_name: &str) -> usize {
    let dir = directory.trim_end_matches(['\\', '/']);
    let mut units = dir.encode_utf16().count();
    if !dir.is_empty() {
        units += 1;
    }
    units += file_name.encode_utf16().count();
    units + 1
}

/// 在目录路径预算内净化文件名：先按 [`sanitize_windows_file_name`] 净化；若
/// `目录\文件名` 超过 259 个 UTF-16 码元（260 含 NUL），截断文件名（优先保留
/// 扩展名，至少保留 1 个码元的 stem）；仍非空。目录本身已占满预算时原样返回
/// 净化名（宿主需使用长路径前缀或拒绝）。
pub fn sanitize_windows_file_name_for_directory(raw: &str, directory: &str) -> String {
    let name = sanitize_windows_file_name(raw);
    let dir = directory.trim_end_matches(['\\', '/']);
    let overhead = dir.encode_utf16().count() + usize::from(!dir.is_empty()) + 1;
    if overhead >= WINDOWS_MAX_PATH_UTF16_UNITS {
        return name;
    }
    let budget = WINDOWS_MAX_PATH_UTF16_UNITS - overhead;
    if name.encode_utf16().count() <= budget {
        return name;
    }
    let (stem, extension) = split_extension(&name);
    let fitted = match extension {
        Some(ext) => {
            let ext_units = ext.encode_utf16().count();
            if ext_units + 2 <= budget {
                let stem_budget = budget - 1 - ext_units;
                let cut_stem = truncate_utf16_units(stem, stem_budget);
                let trimmed_stem =
                    cut_stem.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
                if trimmed_stem.is_empty() {
                    format!("{}.{}", truncate_utf16_units(stem, stem_budget), ext)
                } else {
                    format!("{}.{}", trimmed_stem, ext)
                }
            } else {
                truncate_utf16_units(&name, budget).to_string()
            }
        }
        None => truncate_utf16_units(&name, budget).to_string(),
    };
    let fitted = fitted.trim_end_matches(|c: char| c == '.' || c.is_whitespace());
    if fitted.is_empty() {
        "unnamed".to_string()
    } else {
        fitted.to_string()
    }
}

fn truncate_code_points(value: &str, max_code_points: usize) -> &str {
    match value.char_indices().nth(max_code_points) {
        Some((byte_index, _)) => &value[..byte_index],
        None => value,
    }
}

fn truncate_utf16_units(value: &str, max_units: usize) -> &str {
    let mut used = 0usize;
    for (byte_index, character) in value.char_indices() {
        let units = character.len_utf16();
        if used + units > max_units {
            return &value[..byte_index];
        }
        used += units;
    }
    value
}

fn has_extension(name: &str) -> bool {
    match name.rfind('.') {
        Some(dot) => dot > 0 && dot + 1 < name.len(),
        None => false,
    }
}

/// 扩展名分割：最后一个 `.` 不在位置 0 且后面非空才视为扩展名。
fn split_extension(name: &str) -> (&str, Option<&str>) {
    match name.rfind('.') {
        Some(dot) if dot > 0 && dot + 1 < name.len() => (&name[..dot], Some(&name[dot + 1..])),
        _ => (name, None),
    }
}
