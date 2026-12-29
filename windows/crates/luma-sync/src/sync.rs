//! 同步信封 DTO 与 LWW 合并引擎（docs/sync-protocol-v2.md §8）。
//!
//! 合并语义与 v1 完全一致，唯一刻意冻结得更精确的是第三层破平所用的
//! 「规范 payload」数字格式（见 [`crate::canonical`]）。

use std::collections::{BTreeMap, BTreeSet};
use std::fmt;

use serde::{Deserialize, Deserializer, Serialize, Serializer};
use serde_json::Value;

use crate::canonical::canonical_json;
use crate::error::ProtocolError;

/// v2 同步信封协议版本；`/v2/*` 与 `_luma2._tcp` 的协议主版本。
pub const SYNC_PROTOCOL_VERSION: u32 = 2;

/// 墓碑保留期：30 天（秒）。
pub const TOMBSTONE_RETENTION_SECONDS: f64 = 30.0 * 24.0 * 3600.0;

/// 设备平台标记。仅用于展示与兼容；未知值原样保留，不参与授权。
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum Platform {
    MacOs,
    Windows,
    Android,
    Other(String),
}

impl Platform {
    pub const MACOS: &'static str = "macos";
    pub const WINDOWS: &'static str = "windows";
    pub const ANDROID: &'static str = "android";

    pub fn parse(value: &str) -> Self {
        match value {
            Self::MACOS => Platform::MacOs,
            Self::WINDOWS => Platform::Windows,
            Self::ANDROID => Platform::Android,
            other => Platform::Other(other.to_string()),
        }
    }

    pub fn as_str(&self) -> &str {
        match self {
            Platform::MacOs => Self::MACOS,
            Platform::Windows => Self::WINDOWS,
            Platform::Android => Self::ANDROID,
            Platform::Other(value) => value.as_str(),
        }
    }

    pub fn is_known(&self) -> bool {
        matches!(self, Platform::MacOs | Platform::Windows | Platform::Android)
    }
}

impl From<&str> for Platform {
    fn from(value: &str) -> Self {
        Platform::parse(value)
    }
}

impl From<String> for Platform {
    fn from(value: String) -> Self {
        Platform::parse(&value)
    }
}

impl fmt::Display for Platform {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl Serialize for Platform {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(self.as_str())
    }
}

impl<'de> Deserialize<'de> for Platform {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let value = String::deserialize(deserializer)?;
        Ok(Platform::parse(&value))
    }
}

/// 同步记录。未知 payload 字段原样保留；墓碑的 `payload` 线上必须是 `{}`，
/// 但合并与规范形始终把任何墓碑的 payload 视为 `{}`。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncRecord {
    pub id: String,
    pub device_id: String,
    pub updated_at: f64,
    #[serde(default)]
    pub deleted_at: Option<f64>,
    #[serde(default = "empty_payload")]
    pub payload: Value,
}

fn empty_payload() -> Value {
    Value::Object(serde_json::Map::new())
}

impl SyncRecord {
    /// `deletedAt != null` 即墓碑。
    pub fn is_tombstone(&self) -> bool {
        self.deleted_at.is_some()
    }

    /// 平局裁决用的规范 payload 文本：墓碑恒为 `{}`，否则为 LCJ2(payload)。
    pub fn canonical_payload_text(&self) -> String {
        if self.is_tombstone() {
            "{}".to_string()
        } else {
            canonical_json(&self.payload)
        }
    }

    /// 记录头 + payload 的规范形（墓碑 payload 归一为 `{}`），用于诊断与测试。
    pub fn canonical_json(&self) -> String {
        let mut map = serde_json::Map::new();
        map.insert("id".to_string(), Value::String(self.id.clone()));
        map.insert(
            "deviceId".to_string(),
            Value::String(self.device_id.clone()),
        );
        map.insert(
            "updatedAt".to_string(),
            f64_value(self.updated_at),
        );
        map.insert(
            "deletedAt".to_string(),
            match self.deleted_at {
                Some(value) => f64_value(value),
                None => Value::Null,
            },
        );
        map.insert(
            "payload".to_string(),
            if self.is_tombstone() {
                empty_payload()
            } else {
                self.payload.clone()
            },
        );
        canonical_json(&Value::Object(map))
    }
}

fn f64_value(value: f64) -> Value {
    match serde_json::Number::from_f64(value) {
        Some(number) => Value::Number(number),
        None => Value::Null,
    }
}

/// 一个 dataset 的记录列表。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
pub struct SyncDataset {
    #[serde(default)]
    pub records: Vec<SyncRecord>,
}

/// 同步信封（v2 线上 `protocol` 必须为 2；[`merge`] 本身对版本透明，以便复用
/// v1 fixtures 与保留 `local` 头部）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncEnvelope {
    pub protocol: u32,
    pub device_id: String,
    pub device_name: String,
    pub platform: Platform,
    pub app_version: String,
    pub synced_at: f64,
    /// 可选监听端口提示（1..=65535）；不参与合并。缺失即未知。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transfer_port: Option<u16>,
    #[serde(default)]
    pub datasets: BTreeMap<String, SyncDataset>,
}

impl SyncEnvelope {
    /// 构造一个 datasets 为空的本端信封。
    pub fn new(
        device_id: impl Into<String>,
        device_name: impl Into<String>,
        platform: Platform,
        app_version: impl Into<String>,
        synced_at: f64,
    ) -> Self {
        Self {
            protocol: SYNC_PROTOCOL_VERSION,
            device_id: device_id.into(),
            device_name: device_name.into(),
            platform,
            app_version: app_version.into(),
            synced_at,
            transfer_port: None,
            datasets: BTreeMap::new(),
        }
    }

    /// 校验 v2 协议版本；任何 `protocol != 2` 均返回 `unsupported_protocol`（426）。
    pub fn validate_protocol(&self) -> Result<(), ProtocolError> {
        if self.protocol == SYNC_PROTOCOL_VERSION {
            Ok(())
        } else {
            Err(ProtocolError::UnsupportedProtocol)
        }
    }

    /// 校验版本与信封 `deviceId` 是否等于已鉴权链路对端（不匹配 → 400 `bad_request`）。
    pub fn validate_for_peer(&self, expected_device_id: &str) -> Result<(), ProtocolError> {
        self.validate_protocol()?;
        if self.device_id != expected_device_id {
            return Err(ProtocolError::BadRequest);
        }
        Ok(())
    }

    /// 紧凑 JSON 线格式（字段顺序固定；语义比较不得依赖键序或空白）。
    pub fn encode_json(&self) -> Result<Vec<u8>, ProtocolError> {
        serde_json::to_vec(self).map_err(|_| ProtocolError::InternalError)
    }

    /// 从明文 JSON 解析并校验 `protocol == 2`。
    pub fn decode_v2_json(bytes: &[u8]) -> Result<Self, ProtocolError> {
        let envelope: SyncEnvelope =
            serde_json::from_slice(bytes).map_err(|_| ProtocolError::BadRequest)?;
        envelope.validate_protocol()?;
        if envelope.transfer_port == Some(0) {
            return Err(ProtocolError::BadRequest);
        }
        Ok(envelope)
    }

    /// 从明文 JSON 解析并校验版本与对端 `deviceId`。
    pub fn decode_v2_json_for_peer(
        bytes: &[u8],
        expected_device_id: &str,
    ) -> Result<Self, ProtocolError> {
        let envelope = Self::decode_v2_json(bytes)?;
        envelope.validate_for_peer(expected_device_id)?;
        Ok(envelope)
    }

    /// 信封规范形（LCJ2）：所有墓碑 payload 归一为 `{}`，对象键按码点排序，
    /// 数字按 LCJ2 规范化；`transferPort` 为 `None` 时省略。
    pub fn canonical_json(&self) -> String {
        let mut normalized = self.clone();
        for dataset in normalized.datasets.values_mut() {
            for record in &mut dataset.records {
                if record.is_tombstone() {
                    record.payload = empty_payload();
                }
            }
        }
        match serde_json::to_value(&normalized) {
            Ok(value) => canonical_json(&value),
            Err(_) => "null".to_string(),
        }
    }
}

/// 合并两端的全量快照（docs/sync-protocol-v2.md §8.2）：
/// - 头部字段保留 `local` 原样，仅替换 `datasets`；
/// - 只在一端存在的 dataset 原样透传（记录内容与顺序不变），随后同样执行墓碑清理；
/// - 两端都存在的 dataset 按 id 取并集，逐 id 用 [`winner`] 决胜，并按 id 码点升序排序；
/// - 最后对所有 dataset 丢弃 `updatedAt < now_seconds - 30 天` 的墓碑（严格小于）。
pub fn merge(local: &SyncEnvelope, remote: &SyncEnvelope, now_seconds: f64) -> SyncEnvelope {
    let mut keys: BTreeSet<&str> = BTreeSet::new();
    keys.extend(local.datasets.keys().map(String::as_str));
    keys.extend(remote.datasets.keys().map(String::as_str));

    let mut datasets = BTreeMap::new();
    for key in keys {
        let combined = match (local.datasets.get(key), remote.datasets.get(key)) {
            (Some(local_dataset), Some(remote_dataset)) => {
                merge_dataset(local_dataset, remote_dataset)
            }
            (Some(local_dataset), None) => local_dataset.clone(),
            (None, Some(remote_dataset)) => remote_dataset.clone(),
            (None, None) => continue,
        };
        datasets.insert(
            key.to_string(),
            prune_expired_tombstones(&combined, now_seconds),
        );
    }

    SyncEnvelope {
        datasets,
        ..local.clone()
    }
}

/// 合并两个同名 dataset：按 id 取并集、决胜并按 id 码点升序排序。
/// 单侧重复 id 视为非法输入；实现按「后者覆盖前者」处理，不 panic。
pub fn merge_dataset(local: &SyncDataset, remote: &SyncDataset) -> SyncDataset {
    let mut local_by_id: BTreeMap<&str, &SyncRecord> = BTreeMap::new();
    for record in &local.records {
        local_by_id.insert(record.id.as_str(), record);
    }
    let mut remote_by_id: BTreeMap<&str, &SyncRecord> = BTreeMap::new();
    for record in &remote.records {
        remote_by_id.insert(record.id.as_str(), record);
    }
    let mut ids: BTreeSet<&str> = BTreeSet::new();
    ids.extend(local_by_id.keys().copied());
    ids.extend(remote_by_id.keys().copied());

    let mut records = Vec::with_capacity(ids.len());
    for id in ids {
        match (local_by_id.get(id), remote_by_id.get(id)) {
            (Some(left), Some(right)) => records.push(winner(left, right)),
            (Some(left), None) => records.push((*left).clone()),
            (None, Some(right)) => records.push((*right).clone()),
            (None, None) => {}
        }
    }
    SyncDataset { records }
}

/// 完全确定且与输入顺序无关的胜者（除规范 payload 完全相同时保留 `local`）：
/// 1. `updatedAt` 数值大者胜；
/// 2. 相等 → `deviceId` 按 Unicode 码点字典序大者胜；
/// 3. 再相等 → 规范 payload 文本字典序大者胜（墓碑视为 `{}`，只比较 payload）。
pub fn winner(local: &SyncRecord, remote: &SyncRecord) -> SyncRecord {
    if local.updated_at != remote.updated_at {
        return if local.updated_at > remote.updated_at {
            local.clone()
        } else {
            remote.clone()
        };
    }
    if local.device_id != remote.device_id {
        return if local.device_id > remote.device_id {
            local.clone()
        } else {
            remote.clone()
        };
    }
    if local.canonical_payload_text() >= remote.canonical_payload_text() {
        local.clone()
    } else {
        remote.clone()
    }
}

/// 丢弃超过 30 天保留期的墓碑（`updatedAt < now - 30d`）；存活记录与新鲜墓碑原样保留。
pub fn prune_expired_tombstones(dataset: &SyncDataset, now_seconds: f64) -> SyncDataset {
    let cutoff = now_seconds - TOMBSTONE_RETENTION_SECONDS;
    let records = dataset
        .records
        .iter()
        .filter(|record| !record.is_tombstone() || record.updated_at >= cutoff)
        .cloned()
        .collect();
    SyncDataset { records }
}
