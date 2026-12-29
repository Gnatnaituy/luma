//! Luma 局域网同步与传输协议 **v2** 的可测试核心（Windows 端）。
//!
//! 本 crate 只包含与平台/网络无关的协议类型、纯函数与状态机，不依赖 UI、Tokio
//! 或 axum；可在 macOS/Linux/Windows 上直接跑单元测试。规范性契约见
//! [`docs/sync-protocol-v2.md`](../../../docs/sync-protocol-v2.md)，共享黄金向量见
//! `docs/fixtures/protocol-v2/`，v1 合并 fixtures 见 `docs/fixtures/sync/`。
//!
//! 模块划分：
//! - [`sync`]：同步信封 DTO、LWW 合并、30 天墓碑清理；
//! - [`canonical`]：Luma Canonical JSON v2（LCJ2）；
//! - [`crypto`]：配对秘密、HKDF 链路密钥、方向凭据、`Authorization` 头；
//! - [`pairing`]：邀请 URI/手动文本、配对请求/响应、proof、邀请方认证、会话；
//! - [`aead`]：AES-256-GCM 信封与 AAD 构造；
//! - [`route`]：`/v2/*` 路由解析与规范请求目标；
//! - [`transfer`]：文件/文本 announce、chunk 状态机、SHA-256、Windows 接收命名；
//! - [`discovery`]：`_luma2._tcp` TXT 记录、匹配与候选端点；
//! - [`error`]：稳定错误码与 HTTP 映射。
//!
//! # 最小流程示例
//!
//! ```
//! use luma_sync::{
//!     build_aad, merge, AeadEnvelope, Direction, MessageKind, PairInvite, PairRequest,
//!     PairingSession, PairingSecret, Platform, SyncEnvelope,
//! };
//!
//! // 1. 邀请方生成一次性邀请；加入方解析后发起明文配对请求。
//! let secret = PairingSecret::from_bytes([7u8; 32]);
//! let invite = PairInvite::new(
//!     "11111111-1111-4111-8111-111111111111",
//!     "192.168.1.5",
//!     47821,
//!     secret,
//! )
//! .unwrap();
//! let parsed = PairInvite::parse(&invite.to_uri()).unwrap();
//! let request = PairRequest::create(
//!     &parsed,
//!     "22222222-2222-4222-8222-222222222222",
//!     "Windows PC",
//!     Platform::Windows,
//!     [9u8; 32],
//! )
//! .unwrap();
//!
//! // 2. 邀请方校验 proof 并返回携带 auth 的响应；加入方验证 auth 后派生链路材料。
//! let mut session = PairingSession::new(parsed.clone(), 1_000.0);
//! let response = session
//!     .accept(&request, "MacBook Pro", Platform::MacOs, 1_001.0)
//!     .unwrap();
//! let keys = response.verify_and_derive(&parsed, &request).unwrap();
//!
//! // 3. /v2/sync：方向 AEAD 密钥 + 绑定请求目标与方向的 AAD。
//! let target = "/v2/sync";
//! let aad = build_aad("POST", target, Direction::LowToHigh, MessageKind::Request).unwrap();
//! let local = SyncEnvelope::new(
//!     "11111111-1111-4111-8111-111111111111",
//!     "MacBook Pro",
//!     Platform::MacOs,
//!     "2.0",
//!     2_000.0,
//! );
//! let plaintext = local.encode_json().unwrap();
//! let sealed =
//!     AeadEnvelope::encrypt_random(keys.aead_for(Direction::LowToHigh), &aad, &plaintext).unwrap();
//! let opened = sealed
//!     .decrypt(keys.aead_for(Direction::LowToHigh), &aad)
//!     .unwrap();
//! let remote = SyncEnvelope::decode_v2_json(&opened).unwrap();
//! // 4. 合并规则与 v1 相同（v2 信封 protocol = 2）。
//! let merged = merge(&local, &remote, 2_001.0);
//! assert_eq!(merged.protocol, 2);
//! ```

pub mod aead;
pub mod canonical;
pub mod crypto;
pub mod discovery;
pub mod error;
pub mod limits;
pub mod pairing;
pub mod route;
pub mod sync;
pub mod transfer;
pub mod util;

pub use aead::{build_aad, AeadEnvelope, MessageKind};
pub use canonical::{canonical_json, canonical_number};
pub use crypto::{
    format_authorization_header, parse_authorization_header, verify_authorization_header, AeadKey,
    AuthCredential, Direction, LinkKeys, PairKey, PairingSecret, AUTHORIZATION_SCHEME,
};
pub use discovery::{
    decode_txt_wire, discovery_priority, is_lan_endpoint, select_candidates, service_instance_name,
    sort_discovered_endpoints, Endpoint, ParsedTxt, Role, TxtRecord, SERVICE_TYPE,
    SERVICE_TYPE_DNS, TXT_PROTOCOL_VERSION, TXT_SCHEMA_VERSION,
};
pub use error::{ProtocolError, TransferRejectReason};
pub use limits::{
    MAX_AUTHORIZATION_HEADER_BYTES, MAX_PAIR_BODY_BYTES, MAX_REQUEST_TARGET_BYTES,
    MAX_SYNC_PLAINTEXT_BYTES, MAX_TRANSFER_CONTROL_PLAINTEXT_BYTES,
};
pub use pairing::{
    pair_auth_transcript, pair_proof_transcript, PairInvite, PairRequest, PairResponse,
    PairingSession, PAIR_FAILURE_WINDOW_SECONDS, PAIR_INVITE_VERSION, PAIR_MANUAL_HEADER,
    PAIR_MAX_FAILURES_PER_MINUTE, PAIR_PROTOCOL_VERSION, PAIR_SESSION_TTL_SECONDS,
    PAIR_URI_PREFIX,
};
pub use route::{
    chunk_target, finish_target, parse_v2_target, V2Route, ROUTE_PAIR, ROUTE_SYNC,
    ROUTE_TRANSFER_ANNOUNCE, ROUTE_TRANSFER_CHUNK, ROUTE_TRANSFER_FINISH,
};
pub use sync::{
    merge, merge_dataset, prune_expired_tombstones, winner, Platform, SyncDataset, SyncEnvelope,
    SyncRecord, SYNC_PROTOCOL_VERSION, TOMBSTONE_RETENTION_SECONDS,
};
pub use transfer::{
    deduplicate_windows_file_name, destination_file_name, is_reserved_windows_name,
    is_stale_temporary, sanitize_windows_file_name, sanitize_windows_file_name_for_directory,
    sha256_hex, windows_path_utf16_units, AnnounceOutcome, ChunkOutcome, FinishOutcome,
    ReceivePolicy, Sha256Hasher, TransferAnnounce, TransferAnnounceResponse, TransferFinishRequest,
    TransferFinishResponse, TransferKind, TransferOkResponse, TransferReceiveState,
    MAX_ANNOUNCE_NAME_BYTES, MAX_CHUNK_BYTES, MAX_MIME_BYTES, MAX_NAME_CODE_POINTS,
    MAX_TRANSFER_BYTES, STALE_TEMPORARY_RETENTION_SECONDS, TEMPORARY_PREFIX,
    WINDOWS_MAX_PATH_UTF16_UNITS,
};
pub use util::{
    base64url_decode, base64url_encode, hex_lower_decode, hex_lower_encode, is_canonical_uuid_lower,
    is_lan_ip, is_lowercase_sha256_hex, normalize_host,
};
