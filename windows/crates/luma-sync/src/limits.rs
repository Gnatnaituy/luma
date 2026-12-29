//! HTTP 宿主必须执行的协议硬上限（docs/sync-protocol-v2.md §7.2）。
//!
//! 核心 crate 不实现 HTTP 服务；宿主在读取请求行/头/体与解密前必须按这些常量
//! 拒绝超限输入（通常映射为 413 `payload_too_large` 或 405/401），避免无界内存
//! 与资源耗尽。并发数、读/写超时与总请求时限由宿主设定硬上限。

/// 请求目标（origin-form）最大字节数；超长返回 400 `bad_request`。
pub const MAX_REQUEST_TARGET_BYTES: usize = 2048;
/// `Authorization` 头值最大字节数；超长/非法按 401 `unauthorized` 处理。
pub const MAX_AUTHORIZATION_HEADER_BYTES: usize = 128;
/// `/v2/pair` 明文请求体最大字节数。
pub const MAX_PAIR_BODY_BYTES: usize = 8 * 1024;
/// `/v2/sync` 解密后明文字节数上限（4 MiB）。
pub const MAX_SYNC_PLAINTEXT_BYTES: usize = 4 * 1024 * 1024;
/// 传输控制明文体（announce / finish 请求与各控制响应）最大字节数。
pub const MAX_TRANSFER_CONTROL_PLAINTEXT_BYTES: usize = 8 * 1024;
