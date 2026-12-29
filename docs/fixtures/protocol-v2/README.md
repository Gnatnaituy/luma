# Luma v2 协议黄金向量

本目录的 `*.json` 是 [`docs/sync-protocol-v2.md`](../../sync-protocol-v2.md) 的共享可执行基准，供 macOS / Windows / Android 三端逐项对照。**禁止只在一端修改向量或实现来“修到通过”**；变更需同步规范、向量与三端实现/测试。

| 文件 | 内容 |
| --- | --- |
| `00-constants.json` | 协议版本、命名空间、路由、标签、上限、错误码/拒绝原因表、文件清单 |
| `01-pairing.json` | 邀请 URI/手动文本、proof/auth transcript 与 HMAC、配对请求/响应 JSON、会话时刻、非法邀请 |
| `02-key-derivation.json` | 两组设备 ID 的 HKDF salt/pair key/方向材料、Authorization 头 |
| `03-aead.json` | 7 个典型请求/响应的 AAD、固定 nonce 密文、信封 JSON、Authorization |
| `04-authorization.json` | 方向凭据头值、可接受变体、拒绝情形、跨方向拒绝 |
| `05-sync-envelope.json` | v2 信封规范形（LCJ2）、payload 规范化、v2 合并用例、不支持协议 |
| `06-transfer.json` | 传输消息、目标、SHA-256、状态机场景、announce 拒绝/畸形、Windows 命名/去重/路径预算 |
| `07-discovery.json` | TXT wire、实例名、匹配、局域网地址、候选链/优先级、非法 TXT |

固定 nonce/固定秘密仅用于可复现的黄金向量；生产实现必须使用操作系统 CSPRNG 生成 nonce 与邀请秘密。

合并语义的共享基准仍是 [`../sync/`](../sync/)（11 个 v1 fixtures，只读，v2 实现必须全部复用）。测试入口与运行方式见 [`windows/tests/protocol/README.md`](../../../windows/tests/protocol/README.md)。
