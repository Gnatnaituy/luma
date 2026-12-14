# Luma 局域网文件传输协议 v1（规范）

Mac 端与 Android 端之间双向传文件与文本片段（功能参考 LocalSend，**不做其线缆级协议兼容**）。传输复用 [sync-protocol.md](sync-protocol.md) 已建立的配对关系：同一设备 token 鉴权、同一 HKDF 派生密钥 AES-256-GCM 加密——两端是同一所有者的已配对设备，因此**默认自动接收**，不做逐次确认弹窗（每端有接收开关）。

发现与寻址遵循 [sync-protocol.md](sync-protocol.md) §1 的 DNS-SD 契约（`_luma._tcp`、TXT `txtvers/v/proto/id/role`、端口在 SRV、TXT 不含密钥）。发现只提供地址提示；身份与鉴权仍由 `deviceId`、配对密钥与 token 决定。

---

## 1. 端点与发现

- **Mac 端**：传输路由挂在同步服务的同一端口上（`/v1/transfer/*`），无需新监听。同步服务优先绑定固定端口 **47821**，被占用时回退临时高位端口（sync-protocol §1.1）；同步服务运行期间 Mac 广播 `_luma._tcp`（`role=mac`、`id=<mac deviceId>`）。
- **Android 端**：应用进程存活且已配对期间运行自己的轻量 HTTP 服务（`TransferServer`，`ServerSocket(0)` 随机高位端口）。**运行期间广播 `_luma._tcp`**（`role=android`、`id=<myDeviceId>`，SRV 端口 = 实际传输端口）；停止服务、解除配对或收到 401 时注销广播。未配对/未运行时没有广播。同步信封继续携带 `transferPort` 供旧 Mac 与缓存回退。
- **Android → Mac**：
  1. 候选顺序固定：**本次 NSD 发现的 Mac 端点**（TXT `id == paired.macDeviceId`，`role=mac`/空/缺省）→ **最近成功端点**（`PairedInfo.host/port`）→ **配对初始地址**（`PairedInfo.seedHost/seedPort`）。逐个规范化与校验（拒绝回环 `127/8`·`::1`、带 `%` 的 scoped IPv6、公网；IPv6 小写/去方括号/IPv4-mapped 归一），按 `host:port` 去重，最多 4 个；seed 为回环的邀请会判无候选。共享 `LanEndpointResolver` 串行化 NSD 会话，发现结果有 1 秒短缓存（sync-protocol §1.4）。
  2. 仅 **announce** 阶段允许因网络错误切换候选；`announce` 回包通过 AEAD 验证后固定端点并继续（若 `accepted=false` 则直接返回拒绝），后续 `chunk`/`finish` 中途失败不换地址重试（避免已写入的会话与另一端点状态不一致）。
  3. 401（任一阶段）：不换候选、不重试；清空配对信息（`onUnauthorized` → `clearPaired`），经 `onPairingCleared` 停止 `TransferServer` 与广播，任务失败并提示重新配对。其它非 2xx、解密失败、被拒（`accepted=false`）都不换候选。
  4. **端点在鉴权成功后更新**：`announce` 回包 AEAD 验证通过（无论 `accepted` 与否，均证明对端持有配对密钥且 token 有效）即确认端点并更新最近成功端点（`updatePairedEndpoint`）；`chunk`/`finish` 失败不更新。
- **Mac → Android**：
  1. **两份端点并存**：`discovery` 来自 `NetServiceBrowser`/`NetService` 发现 `role=android`（或缺省）且 `id` 属于钥匙串已配对设备表的服务（解析 IP + SRV 端口并校验为局域网地址）；`sync` 来自同步信封 `transferPort` + `/v1/sync` 连接对端 IP。两份分别持久化：`luma.transfer.sync-endpoints.v1` 与 `luma.transfer.discovery-endpoints.v1`；旧 key `luma.transfer.endpoints.v1` 继续镜像「当前最佳端点」以兼容旧版/降级。首次升级只有两份新 key 都不存在时才迁移旧 key（无 `source` → `sync`，`source=discovery` → `discovery`）。
  2. **主端点与回退端点**：24 小时内刷新过的 `discovery` 优先；否则 `sync`；只有过期的 `discovery` 时退回它（UI 显示离线）。另一来源若有效且 ip/port 不同，作为回退端点。
  3. **announce 阶段回退**：发送时按 `[主端点, 回退端点]` 顺序尝试 `announce`，仅在网络层错误（连不上/超时/连接中断等 `URLError`）时换下一个；401、非 2xx、解密/响应校验失败、被拒（`accepted=false`）都不换端点。`announce` 被接受后固定该端点，后续 `chunk`/`finish` 不换地址重试。
  4. **刷新与在线语义**：发送成功（finish 通过）后刷新实际使用端点的 `updatedAt`（来源不变）；24 小时 TTL 只用于 UI 的「在线 / 24 小时内未同步」提示，不是发送的硬性拦截：有端点就会尝试发送，失败在发送任务与传输记录中标错并显示原因（不静默）。
  5. **服务移除**：发现服务移除或解析失败只清 `discovery` 端点，`sync` 端点保留并回退为主端点；收到有效同步信封时更新 `sync` 并清除该设备的 `discovery` 条目（同步是权威地址）。只有两份端点都没有时才提示端点未知（先在手机上打开一次 Luma/同步一次）。
- **安全边界**：TXT/服务发现信息未经认证，可被局域网内其它主机伪造；`id` 匹配只用于路由，不作为身份证明。Mac 只向已配对 `deviceId` 的端点发送密文；即使被伪造指向攻击者，攻击者没有配对密钥/token，无法解密或写入。Android 接收端只接受持有已配对 token 的请求。TXT 不得包含密钥/token/proof；候选 host 必须通过 `isLocalHost` 私网校验。

## 2. 鉴权与加密

- 请求头 `Authorization: Luma <token>`，与同步协议 §2 相同；撤销设备即断传输。Android 侧同步或传输收到 401 时清空配对、停止接收服务与广播；Mac 侧撤销后 token 立即失效，并停止把该设备视为已配对端点（发现也不再接受该 `deviceId`）。
- 请求与响应体均为 `{nonce, ciphertext}` 信封（协议 §3 同款）：AES-256-GCM，密钥 = 同一 HKDF 派生值（salt/info 不变），**AAD = 请求路径含查询串的 UTF-8 字节**（如 `/v1/transfer/chunk?sid=<uuid>&seq=3`）。chunk 的 AAD 含 `seq`，天然防乱序重放。
- nonce 每请求随机 12 字节。明文：announce/finish 为 JSON；chunk 为**原始字节**（非 base64，省 33% 流量）。
- 端点发现不改变鉴权与加密：每个请求仍独立校验 token 与 AEAD；请求仍发往通过私网校验的地址。请求内容由 AEAD 加密，但 `Authorization` 头与请求目标在局域网内走明文 HTTP——请只在可信局域网开启同步/传输。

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
- **失败不静默**：发送失败（网络中断/端点过期/被拒绝/校验失败/401）在发送 UI 标错并写入一条 `status=failed` 的传输记录；Mac 发送任务列表显示错误原因，Android 传输队列与记录显示失败原因（含 401 时提示重新配对），不会在失败时静默丢弃或显示成功。Android 全部候选网络失败时给出可操作文案（同 Wi-Fi/非访客/AP 隔离、Mac 已开启局域网同步、关闭 VPN、模拟器不支持 mDNS、OEM 联网权限、macOS 本地网络访问）。接收端残留 tmp 由下次启动清理（`启动时删除 >24h 的 .tmp-*`）。
- **在线提示**：Mac 目标列表的「在线/可能离线」只是基于主端点 24h TTL 的提示，不阻止发送；实际可用性以发送结果为准（主端点不可达时 announce 阶段会尝试回退端点）。Android 端不展示 24h TTL。
- **重试边界**：Mac → Android 仅 announce 阶段按主/回退端点重试网络错误；Android → Mac 仅 announce 阶段按候选链重试网络错误。announce 成功后 `chunk`/`finish` 失败不换端点重试（会留下会话残留，由接收端清理/作废）。

## 6. 一致性测试

分块加密往返、净化、去重命名、announce 幂等、乱序/越界 chunk、finish 校验失败路径——两端各自单测覆盖；加密与 HKDF 复用 sync 协议已有测试基座。

发现/寻址相关（不依赖真实 mDNS 的纯逻辑）由两端单测覆盖：

- **Mac**（`EndpointDiscoveryTests.swift`、`TransferFallbackTests.swift`）：`EndpointDiscoveryTests.swift` 覆盖 DNS-SD 常量、实例名、TXT 构造/解析（畸形/大小写/旧广播）、按 `id`/`role` 匹配、sockaddr→IP、地址优先级与私网校验、固定端口与监听生命周期状态机、配对会话 `expiresAt`、双端点存储/主备选择/服务移除回退、旧 key 迁移与旧 JSON 兼容、`stopDiscovery` 未启动安全（`startDiscovery` 幂等由 `guard discovery == nil` 代码保证，真实 Bonjour 启动/停止需端到端验证）；`TransferFallbackTests.swift` 通过注入 HTTP transport 验证 announce 网络错误回退主/备端点、401/非 2xx/畸形响应/被拒不换端点、chunk 网络错误不切端点、成功后刷新所用端点来源。
- **Android**（`LanDiscoveryTest.kt`、`LanEndpointResolverTest.kt`、`PairedPayloadCodecTest.kt`）：TXT 构造/解析/匹配、地址筛选排序、候选排序/去重/上限 4/非法过滤、resolver 并发串行与 1 秒短缓存、配对候选（发现 → invite）、`PairedInfo` seed 默认值与旧密文/损坏 seed 回退。`TransferClient` 的 401/端点确认与 `SyncCoordinator` 的候选回退尚无 JVM 单测；其中端点确认与候选回退已由真机 E2E 覆盖，401 清理仅有代码路径复核（未在真机触发撤销），`MulticastLock` 与 API 26–33 旧 NSD 路径需在旧设备上验证（Android 模拟器不支持 mDNS）。
- 真实跨设备发现与恢复（2026-12-15，同一 Wi-Fi：Mac `192.168.31.20`、Android 17 真机 `192.168.31.253`）：
  - **固定端口与广播**：Mac 新构建监听 `47821`，Bonjour 广播 `Luma-bc952a36`，TXT `txtvers=1/v=1/proto=1/id=<macId>/role=mac`，SRV 端口 `47821`；升级前 Android 旧配对缓存为 `192.168.31.20:54922`（旧 Mac 临时端口），NSD 发现后候选为 `[发现 47821, last-known/seed 54922]`，同步成功并刷新 last-known 为 `47821`。
  - **端口冲突回退与恢复**：占住 `47821` 后重启 Mac，`NWListener` 回退临时端口 `54923`，Bonjour SRV 同步更新；Android 重启后 NSD 发现 `192.168.31.20:54923`，候选为 `[54923, 47821, 54922]`（分别来自发现、最近成功、配对 seed），同步成功并将 last-known 更新为临时端口；释放 `47821` 重启 Mac 后，Android 再次发现并回到 `47821`。
  - **双端发现与缓存**：Android 传输服务广告 `Luma-54579687`（`role=android`、SRV 端口随进程重建变化，测试中见 `43301`/`41707`/`45145`）；Mac `NetServiceBrowser` 解析后写入 `discovery` 端点，与同步写入的 `sync` 端点并存；旧 key `luma.transfer.endpoints.v1` 镜像 discovery 端点；同步到达时清 discovery 并以 sync 为准；Android 进程重启后同步与发现均刷新到新 `transferPort`。
  - **双向文件/文本传输**：Android→Mac 文本片段通过发现端点成功落盘 `~/Downloads/Luma/剪贴板片段-*.txt` 并写传输记录；Mac→Android 文本通过 Bonjour 发现到的 Android 传输服务成功送达（手机 `transfer-*` 记录与提示可见）；Mac 端 `sendTargets` 显示发现端点、Android 端日志见「传输端点已确认」。
  - **崩溃回归**：Android 17 真机实测 NSD 超时/注销后不再出现 `RejectedExecutionException`（旧构建崩溃已修复），超时后正常回退同步；无 crash buffer 记录。
  - 仍属真机手工验证项：真实路由器 **DHCP 换 IP**（与端口回退共用 NSD/SRV 解析路径，但本次未切换路由器地址）、**401 清配对**（同步/传输）、**重新扫码配对**时的 NSD 候选流程、**旧客户端兼容矩阵**、Android API 26–33 旧 NSD 路径与 `MulticastLock`；Mac→Android 的 announce 回退仅由注入 transport 的单测覆盖，未在真实网络制造失败。Android 模拟器不支持 mDNS，不能作为发现链路验收环境；旧客户端兼容路径见 sync-protocol §1.5。
