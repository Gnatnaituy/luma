# 协议一致性测试入口（Windows / Rust）

本目录是三端（macOS / Android / Windows）v2 协议一致性测试在 Windows 侧的入口说明。协议规范见 [`docs/sync-protocol-v2.md`](../../../docs/sync-protocol-v2.md)，共享数据位于：

- `docs/fixtures/protocol-v2/*.json`：v2 黄金向量（配对、密钥派生、AEAD/AAD、Authorization、同步规范形与合并、传输状态机/命名、发现/TXT）。
- `docs/fixtures/sync/*.json`：v1 共享合并 fixtures（11 个；**只读**，v2 实现必须全部复用并通过）。

## 运行

```sh
cd windows
cargo test -p luma-sync
```

`luma-sync` 的集成测试直接读取仓库真实路径（`env!("CARGO_MANIFEST_DIR")/../../../docs/fixtures/...`），不复制 fixtures：

| 测试文件 | 覆盖 |
| --- | --- |
| `crates/luma-sync/tests/merge_fixtures.rs` | 全部 v1 合并 fixtures；头部保留 local、幂等、dataset 交换律 |
| `crates/luma-sync/tests/golden_vectors.rs` | 全部 v2 黄金向量；并校验黄金目录与 `00-constants.json` 的 `goldenFiles` 清单一致 |
| `crates/luma-sync/tests/protocol_coverage.rs` | 原语 KAT、随机 nonce、信封/路由畸形、配对会话过期/限速/单次、LCJ2 与合并边界、传输块/上限/策略、Windows 命名/路径预算、TXT/端点边界 |

黄金向量中的字节级契约（transcript、HMAC、HKDF、AAD、密文、TXT wire、LCJ2、净化/去重结果）必须逐字节一致；JSON 契约（配对请求/响应、同步信封、传输消息）按解析后的语义比较，键序与空白不敏感（黄金文件中的紧凑 JSON 仅作参考）。

## 三端对齐流程

1. Mac/Android 实现 v2 时，直接读取同一组 `docs/fixtures/protocol-v2/*.json` 与 `docs/fixtures/sync/*.json`，逐项断言。
2. 发现向量与实现冲突时，先核对 `docs/sync-protocol-v2.md` 的精确字节串与标签；禁止只改一端实现或只改黄金文件“修到通过”。
3. 新增/修改黄金向量必须同时更新规范、三端实现与三端测试；`00-constants.json.goldenFiles` 必须与目录文件一一对应。
4. Windows 侧不实现 v1 服务端；`protocol=1` 仅用于复用 v1 合并 fixtures 验证 LWW 语义，线上 v2 信封必须 `protocol=2`。

## 维护提示

- 黄金向量由独立的 Node.js `crypto`（HKDF/HMAC/AES-256-GCM）与独立 LCJ2/合并实现生成并交叉核对；Rust 测试对同一向量做逐字节验证（含固定 nonce 密文与同步明文重编码）。
- 修改 `docs/fixtures/protocol-v2/` 后运行 `cargo test -p luma-sync`；若新增向量文件，记得同步 `goldenFiles` 与 `tests/golden_vectors.rs` 的读取逻辑（目录清单测试会拦住遗漏）。
- 仅修改 `windows/crates/luma-sync/**`、`docs/sync-protocol-v2.md`、`docs/fixtures/protocol-v2/**` 与本目录；不要改动 v1 文档与 `docs/fixtures/sync/**`。
