# Luma 局域网文件传输协议 v1（规范）

Mac 端与 Android 端之间双向传文件与文本片段（功能参考 LocalSend，**不做其线缆级协议兼容**）。传输复用 [sync-protocol.md](sync-protocol.md) 已建立的配对关系：同一设备 token 鉴权、同一 HKDF 派生密钥 AES-256-GCM 加密——两端是同一所有者的已配对设备，因此**默认自动接收**，不做逐次确认弹窗（每端有接收开关）。

---

## 1. 端点与发现

- **Mac 端**：传输路由挂在同步服务的同一端口上（`/v1/transfer/*`），无需新监听。
- **Android 端**：应用进程存活期间运行自己的轻量 HTTP 服务（ServerSocket，随机高位端口）。
- **Android → Mac**：地址来自配对信息（`settings.paired`），无需发现。
- **Mac → Android**：
  1. Android 的同步信封头部新增可选字段 `transferPort`（服务监听端口；字段缺失=未监听，接收方按协议 §4 前向兼容规则忽略）。
  2. Mac 的同步服务在处理 `/v1/sync` 时记录连接对端 IPv4 与该端口，缓存为设备端点
     `luma.transfer.endpoints.v1 = {deviceId: {ip, port, updatedAt}}`。
  3. Mac 发送时用缓存端点；端点 24 小时内刷新过才视为在线，连不上即在 UI 报「设备不在线」。手机端点随每次同步自动刷新。

## 2. 鉴权与加密

- 请求头 `Authorization: Luma <token>`，与同步协议 §2 相同；撤销设备即断传输。
- 请求与响应体均为 `{nonce, ciphertext}` 信封（协议 §3 同款）：AES-256-GCM，密钥 = 同一 HKDF 派生值（salt/info 不变），**AAD = 请求路径含查询串的 UTF-8 字节**（如 `/v1/transfer/chunk?sid=<uuid>&seq=3`）。chunk 的 AAD 含 `seq`，天然防乱序重放。
- nonce 每请求随机 12 字节。明文：announce/finish 为 JSON；chunk 为**原始字节**（非 base64，省 33% 流量）。

## 3. 路由

| 路由 | 明文体 | 响应明文体 |
| --- | --- | --- |
| `POST /v1/transfer/announce` | `{id, kind, name, size, mime, sha256}` | `{accepted, reason?}` |
| `POST /v1/transfer/chunk?sid=<id>&seq=<n>` | 原始字节，≤ 1 MiB | `{"ok":true}` |
| `POST /v1/transfer/finish?sid=<id>` | `{}` | `{ok, path}` |

- `id`：UUID 小写；`kind`：`file` \| `text`；`sha256`：内容 SHA-256 十六进制小写；
  `text` 的 size 为 UTF-8 字节数，name 为展示标题（可为空）。
- **announce**：接收端检查接收开关与磁盘余量，预创建 `{destDir}/.tmp-<id>`；`accepted=false` 即拒绝（reason 供展示）。同一**进行中**会话的 `id` 重复 announce 幂等：返回原判定、不重置已写字节；finish/作废后同 `id` 视为新传输。
- **chunk**：`seq` 从 0 起严格递增，越界/乱序/超长（>1 MiB）一律 400，会话作废（删 tmp）；协议只上限单块 1 MiB，不要求每块固定 1 MiB。写满 `size` 后忽略多余 chunk。
- **finish**：接收端重算 SHA-256，匹配则 tmp 原子改名到最终名，不匹配 410（校验失败）并删 tmp。响应 `path` 为接收端本地路径（仅展示用）。
- 单文件上限 **4 GiB**；`size` 与实际字节不符按校验失败处理。

## 4. 目的地与记录

- Mac：`~/Downloads/Luma/<净化名>`，重名追加 ` (2)`、` (3)`…。净化：去路径分隔符与控制字符、保留 Unicode、长度上限 180，空名回退 `unnamed`。
- Android：应用私有 `filesDir/received/<净化名>`（重名同样去重），UI 提供打开/分享（FileProvider），不申请存储权限。
- 双端各自持久化传输记录（各自 store 文件）：`{id, direction(sent/received), kind, name, size, at, path, peer, status(done/failed)}`，仅 UI 展示用，不同步。
- 文本片段（`kind=text`）：接收端落盘为 `.txt` 并在 UI 提供一键复制；Mac 端文本固定落盘为 `~/Downloads/Luma/剪贴板片段-<time>.txt` 并写入系统剪贴板，Android 端记录行提供「复制」按钮。

## 5. 进度与通知

- 发送端进度 = 已确认 chunk 累计 / size；接收端进度同理（tmp 文件大小）。
- 接收完成：Mac 发系统通知（点击打开所在文件夹）；Android 发系统通知（应用内列表可打开）。
- 发送失败（网络中断/拒绝/校验失败）在 UI 标记错误并清理本地资源；接收端残留 tmp 由下次启动清理（`启动时删除 >24h 的 .tmp-*`）。

## 6. 一致性测试

分块加密往返、净化、去重命名、announce 幂等、乱序/越界 chunk、finish 校验失败路径——两端各自单测覆盖；加密与 HKDF 复用 sync 协议已有测试基座。
