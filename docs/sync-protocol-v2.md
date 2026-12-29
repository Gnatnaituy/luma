# Luma 局域网同步与传输协议 v2（规范）

> 状态：**线格式与密钥派生标签已冻结**（2026-12-28）。本文档是 macOS、Windows、Android 三端 v2 实现的**规范性契约**；`luma-sync`（Rust）与 `docs/fixtures/protocol-v2/*.json` 是它的可执行基准。
>
> 本文档只定义 v2。v1 的 [`sync-protocol.md`](sync-protocol.md) 与 [`transfer-protocol.md`](transfer-protocol.md) 全部冻结，不因 v2 修改；v2 使用独立的协议版本命名空间、路由、DNS-SD 服务类型与密钥标签。

规范用语：**MUST / MUST NOT** 为强制要求，**SHOULD** 为强烈建议，**MAY** 为可选。所有多字节整数在协议中均为无符号十进制文本或 JSON 整数；所有哈希、HMAC、HKDF 输出均为原始字节，除特别说明外使用**无填充 base64url（RFC 4648 §5）**。

**未决/变更规则**：任何线格式、字节串、标签、字段名、错误码或黄金向量的修改都必须同时更新本文档、`docs/fixtures/protocol-v2/` 与三端实现（Mac/Android v2 落地后），禁止只在一端“修到通过”。v2 落地后不得复用已有标签或向量文件改变语义；不兼容演进必须使用新协议版本或新标签。

---

## 1. 拓扑、身份与信任

- 每台设备有稳定的 UUID `deviceId`，规范形式为**小写** `8-4-4-4-12` 十六进制（36 字符）。`deviceId` 是身份；设备名与平台只用于展示和兼容，不参与授权。
- 信任是**成对**的：A 与 B 配对后得到一条独立链路；不自动信任 B 已配对的其他设备，不在两条链路之间共享密钥、凭据、端点缓存或同步数据。三台设备全互连需要三条独立配对。
- 每台设备在开启同步/传输服务时同时监听并广播，也可主动连接任一已配对且已发现的设备。没有中心节点、没有中继、没有群组密钥、没有云端账号。
- 身份匹配看 `deviceId`；`host:port` 只是可变的端点线索。发现信息（DNS-SD/TXT）和配对邀请里的端点只是**地址提示**，不是身份证明。
- 链路安全材料由配对秘密与双方 `deviceId` 经 HKDF 派生（§5）。撤销一条链路 = 删除本地该链路的长期材料；对端后续请求立即 401。对端收到 401 后删除该链路、停止向它发送并提示重新配对；**不得**自动回退到同一对设备的旧 v1 信任或复用旧密钥。
- v2 只在可信局域网使用：`Authorization` 凭据与 HTTP 请求目标在局域网上是明文，载荷由 AEAD 保护。v2 不是公网协议。

---

## 2. 版本号与命名空间

以下版本号相互独立，不得混用：

| 名称 | v2 取值 | 位置 |
| --- | --- | --- |
| 配对邀请 schema 版本 | `v=2` | 邀请 URI 查询参数 |
| 配对协议版本 | `protocol=2` | 配对请求/响应 JSON；proof/auth 域标签 `luma-v2/...` |
| 同步协议版本 | `protocol=2` | 同步信封；`/v2/*` 路由；`_luma2._tcp` |
| TXT schema 版本 | `txtvers=2` | DNS-SD TXT |
| TXT 协议版本 | `proto=2` | DNS-SD TXT |
| 传输协议 | v2 路由与消息（无独立版本字段） | `/v2/transfer/*` |

命名空间：

| 用途 | v1（冻结） | v2 |
| --- | --- | --- |
| DNS-SD 服务类型 | `_luma._tcp` | `_luma2._tcp`（浏览完整形式 `_luma2._tcp.`） |
| 路由前缀 | `/v1/` | `/v2/` |
| 同步信封 `protocol` | `1` | `2` |
| 邀请 | `luma://pair?v=1...` | `luma://pair?v=2...` |
| AEAD 密钥派生 | `salt="luma-sync-v1"+macId+androidId`，`info="luma-aead-v1"` | §5 的 `luma-v2/*` 标签 |
| 认证 | 明文共用 bearer token `Luma <token>` | 方向凭据 `Luma2 <credential>`（§5.4） |

v2 的同步/传输复用 v1 的数据集与合并语义，但**不复用** v1 密钥、token、邀请秘密或 AEAD 密钥。

---

## 3. 发现、寻址与端点

### 3.1 监听与端口

- 每台设备开启同步/传输服务时同时作为服务端监听（v2 路由涵盖配对、同步与传输）。桌面端（macOS/Windows）常驻；Android 仅在进程存活、服务开启且已配对/允许接收时监听。服务默认关闭。
- 优先绑定固定端口 **47821**；若端口被占用或绑定失败，回退到系统分配的临时高位端口。**实际端口以 DNS-SD SRV 为准**，也写入配对邀请的初始端点；邀请中的端口只是首次配对与最终回退地址。
- 双栈设备（保留 v1 的 Mac/Android）可以共用或分开监听 v1/v2；**每条 DNS-SD 记录必须指向实际可用的服务端口**。Windows 首期只实现 v2，不实现 v1 服务端，也不冒充 `role=mac`。
- 监听器 MUST 只接受通过局域网校验的对端来源地址（§3.4），拒绝公网来源；默认不暴露到公网。

### 3.2 DNS-SD 广播

| 项 | 规范 |
| --- | --- |
| 服务类型 | `_luma2._tcp`（无尾点）；完整 DNS 名 `_luma2._tcp.`；与 v1 `_luma._tcp` 物理隔离 |
| 实例名 | `Luma-<deviceId 前 8 个字符>`（例如 `Luma-22222222`）；仅展示；mDNS 重名后缀不影响身份；**不得**用实例名匹配身份 |
| SRV | 实际监听端口；TXT 不含端口、IP、主机名、设备名 |
| TXT 键 | 仅 `txtvers`、`proto`、`id`、`role`；不得包含密钥、token、凭据、proof、设备名或地址 |

TXT 字段：

| 键 | 值 | 必填 | 说明 |
| --- | --- | --- | --- |
| `txtvers` | `2` | 是（发射时） | TXT schema 版本；解析后可忽略/容错 |
| `proto` | `2` | 是（发射时） | v2 协议版本；匹配时 MUST 等于 `2` |
| `id` | `<deviceId>` | 是 | 广播方小写 UUID；与配对链路和信封 `deviceId` 同值 |
| `role` | `desktop` \| `mobile` | 是（发射时） | **粗粒度角色提示**，仅展示/诊断：macOS/Windows → `desktop`，Android → `mobile`（未知平台按 `desktop`） |

TXT wire 编码（DNS-SD 原生形式）：按 `txtvers`、`proto`、`id`、`role` 顺序，每项编码为 `1 字节长度 L + L 字节 UTF-8 文本 "key=value"`，连续拼接，无分隔符；单项 `1..=255` 字节，总长 ≤ 65535 字节。黄金向量给出精确十六进制。

解析规则（前向兼容）：

- 逐个读取长度前缀；截断、非 UTF-8 → 400 `bad_request`。
- 忽略不含 `=` 或空键的条目；键与值去首尾空白；未知键忽略但可保留；重复键后者覆盖前者。
- `txtvers`/`proto` 解析为无符号十进制整数，无法解析视为缺失；`role` 归一为小写；未知取值保留但不参与匹配。
- **身份匹配只要求** `proto == 2` 且 `id` 去空白后与已配对 `deviceId` 大小写敏感精确相等。`txtvers` 与 `role` **不得**导致拒绝或授权；TXT 本身未经认证，匹配 `id` 只用于路由。

### 3.3 发现方向

- 每台设备浏览 `_luma2._tcp`，接受 TXT `proto=2` 且 `id` 属于本地已配对对端表的实例；`role` 仅用于展示。未知 `id`、`proto != 2` 或未配对设备的实例丢弃，不写端点缓存。
- 发现只刷新 `discovery` 端点；是否真正可达与对端身份最终由请求的 `Authorization` + AEAD 验证决定。
- 发现失败/超时不是致命错误：跳过发现端点，继续使用最近成功端点与邀请初始端点。

### 3.4 地址安全边界

对端地址必须通过局域网校验；公网、回环（`127.0.0.0/8`、`::1`）、未指定、组播地址一律丢弃：

- IPv4 允许：`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`169.254.0.0/16`（链路本地）、`100.64.0.0/10`（CGNAT）。
- IPv6 允许：`fc00::/7`（ULA）、`fe80::/10`（链路本地）；带 `%zone` 的 scoped IPv6 拒绝；IPv4-mapped `::ffff:a.b.c.d` 归一为 IPv4 后按 IPv4 判断。
- 主机名只做语法校验（RFC 1123 标签，总长 ≤253，转小写，去一个尾点）；连接前宿主 MUST 解析并对解析出的**每个** IP 执行上述校验；拒绝 `localhost` / `*.localhost`。纯数字/点组成但无法解析为 IP 的字面量（如 `192.168.001.1`、`127.1`）一律拒绝，不得当作主机名。邀请中的主机提示同样规则（IPv4、无方括号 IPv6、主机名）；IPv6 归一为压缩小写形式，IPv4-mapped 归一为 IPv4。

### 3.5 候选链与刷新

发起配对、同步、传输前解析候选端点，顺序固定：

1. **本次发现的 v2 端点**（匹配 `id` 与 `proto=2`）：先按优先级稳定排序（`sort_discovered_endpoints`），过滤非法/去重后最多取 2 个；
2. **最近一次鉴权成功的端点**（1 个）；
3. **配对邀请中的初始端点**（1 个；seed）。

规则：

- 端口 1–65535；主机按 §3.4 归一；按归一化 `(host, port)` 去重（保留最先出现者）；最多 **4** 个候选。发现端点优先级（稳定排序，数值越小越优先）：`0` IPv4 非链路本地私有/CGNAT → `1` IPv6 ULA → `2` IPv4 链路本地 → `3` IPv6 链路本地 → `4` 非法（丢弃）→ `5` 主机名。
- **只有网络层错误**（连接失败、超时、IO/连接中断）才切换到下一个候选。`401`、其它非 2xx、解密失败、协议版本错误、配对被拒都不换候选。
- **401**：不换候选、不重试；清空该链路材料（等价于对端撤销），停止向它发送，提示重新配对。Android 同时停止相关服务/广播。不得自动用旧 v1 链路“复活”。
- **端点刷新**：只有完成鉴权（`Authorization` 校验通过）且 AEAD 验证通过的回包，才能把实际连通的 `host:port` 记为最近成功端点。同步成功（响应解密并合并应用）后更新；传输在 `announce` 回包通过 AEAD 验证后更新（无论 `accepted` 与否），`chunk`/`finish` 失败不更新。配对成功（响应 auth 验证通过）后记录邀请初始端点为 seed、实际成功端点为最近成功端点；配对失败不改既有链路/端点。
- **传输固定端点**：仅 `announce` 阶段允许因网络错误按候选链回退；`announce` 回包通过 AEAD 验证后固定端点，后续 `chunk`/`finish` 失败不换地址重试。
- 宿主 HTTP 客户端 MUST 关闭系统代理与自动重定向，只连接通过校验的私网地址；不得把请求带到公网或未校验端点。

---

## 4. 配对

配对只建立一条成对链路，不传输同步数据。邀请秘密只经屏幕/手动通道传递，**不进入发现 TXT，也不经网络发送**。网络上只出现 HMAC proof 与邀请方 HMAC 认证；响应不再下发明文共用 bearer token。

### 4.1 邀请 URI

```
luma://pair?v=2&inviter=<inviterDeviceId>&host=<host>&port=<port>&key=<base64url 32B secret>
```

参数顺序固定（生成时）：

| 参数 | 规范 |
| --- | --- |
| `v` | 固定 `2`；其它值解析为 426 `unsupported_protocol` |
| `inviter` | 邀请方 `deviceId`（小写 UUID） |
| `host` | 初始端点提示：IPv4、无方括号 IPv6 或主机名（§3.4）；生成时归一化 |
| `port` | 初始端口，规范十进制整数 `1..=65535`（仅 ASCII 数字、不得为 0、不得有前导零/加号） |
| `key` | 32 字节随机秘密的无填充 base64url（43 字符）；每次邀请重新生成 |

- 生成：仅保留 RFC 3986 unreserved 字符 `A-Z a-z 0-9 - . _ ~`；其它字节编码为大写 `%XX`（例如 IPv6 `fd00::1` 写作 `host=fd00%3A%3A1`）。解析时对键和值做 percent 解码，`+` 不视为空格；非法 `%` 编码 → 400。
- 解析：前缀必须精确为 `luma://pair?`（`PairInvite::parse` 先 trim 整段文本）；`host` 值去首尾空白后按 §3.4 归一。参数可任意顺序；未知参数、重复参数、缺失参数、空段、`#`、非规范端口/非规范 base64url（含填充、错误长度、非规范尾比特）一律 400 `bad_request`。`v` 缺失 → 400；`v != 2` → 426。
- 邀请生成时拒绝 `localhost`/`*.localhost`、方括号 IPv6、zone id、空白、非法主机名；IP 是否属于私网由候选校验决定（例如回环 IP 可被解析但不会进入候选链，配对会因无候选失败）。
- 配对秘密是 32 字节随机数（操作系统 CSPRNG）；邀请会话 10 分钟过期、单次成功即作废、限速（§4.5）。

### 4.2 手动邀请文本

```
luma-pair-v2
inviter=<inviterDeviceId>
host=<host>
port=<port>
key=<base64url 32B secret>
```

- 生成：固定 5 行、UTF-8、LF 换行、**无尾随换行**；`host` 为归一化后的裸地址（IPv6 不编码）；`key` 同 URI。`PairInvite::parse` 自动区分：以 `luma://` 开头按 URI，否则按手动文本。
- 解析：接受 CRLF（统一为 LF）、忽略空行与行首尾空白；首个非空行必须精确为 `luma-pair-v2`；其后每行 `key=value`，键只能是 `inviter`/`host`/`port`/`key`，必须恰好出现一次（顺序任意）；未知/重复/缺失行 → 400。解析结果与 URI 形式归一化一致。

### 4.3 配对请求与响应 JSON

`POST /v2/pair` 请求与 200 响应均为**明文 JSON**（不套 AEAD、不带 `Authorization`）；proof/auth 用邀请秘密做 HMAC。未知 JSON 字段 MUST 忽略；字段名大小写敏感。字段顺序与空白不参与语义；黄金向量给出紧凑序列化参考。

请求：

```json
{
  "protocol": 2,
  "inviterDeviceId": "<inviter UUID>",
  "joinerDeviceId": "<joiner UUID>",
  "joinerDeviceName": "Windows PC",
  "joinerPlatform": "windows",
  "nonce": "<base64url 32B>",
  "proof": "<base64url 32B HMAC>"
}
```

响应（200）：

```json
{
  "protocol": 2,
  "inviterDeviceId": "<inviter UUID>",
  "inviterDeviceName": "MacBook Pro",
  "inviterPlatform": "macos",
  "joinerDeviceId": "<joiner UUID>",
  "nonce": "<base64url 32B，与请求相同>",
  "auth": "<base64url 32B HMAC>"
}
```

校验规则：

- 两个 `deviceId` 必须是小写规范 UUID 且互不相同；`protocol` 必须为 `2`（任何其它值 → 426 `unsupported_protocol`）。
- `nonce`、`proof`、`auth` 必须是 32 字节的无填充规范 base64url（43 字符）；`nonce` 由加入方每次配对随机生成（32 字节 CSPRNG），不得复用。
- 设备名：1–128 个 Unicode 码点、≤512 UTF-8 字节，不含 Unicode 控制字符（Cc，含 C0/DEL/C1）与 U+2028/U+2029（因此 transcript 换行分隔无歧义）。
- 平台：1–32 字节小写 ASCII `[a-z0-9_-]`；已知值 `macos`、`windows`、`android`，未知值原样保留用于展示，不参与授权。
- 字段格式错误 → 400 `bad_request`；proof 不匹配/邀请方不匹配/会话过期/已用/限速 → 403 `pairing_rejected`。

### 4.4 proof 与邀请方认证（精确字节串）

所有 transcript 为 UTF-8、LF（`\n`）分隔、**无尾随换行**；字段值按上述校验后原样拼接（不做 JSON 转义；设备名不得含换行/控制字符）。

**proof 输入字节串**：

```text
luma-v2/pair-proof
protocol=2
inviter=<inviterDeviceId>
joiner=<joinerDeviceId>
joinerName=<joinerDeviceName>
joinerPlatform=<joinerPlatform>
nonce=<base64url(nonce)>
```

```
proof_bytes = HMAC-SHA256(key = pairing_secret, message = proof_input)
proof       = base64url_unpadded(proof_bytes)        # 43 字符
```

**邀请方认证输入字节串**：

```text
luma-v2/pair-auth
protocol=2
inviter=<inviterDeviceId>
inviterName=<inviterDeviceName>
inviterPlatform=<inviterPlatform>
joiner=<joinerDeviceId>
nonce=<base64url(nonce)>
proof=<base64url(proof)>
```

```
auth_bytes = HMAC-SHA256(key = pairing_secret, message = auth_input)
auth       = base64url_unpadded(auth_bytes)          # 43 字符
```

- `nonce`/`proof` 在 transcript 中使用其**规范 base64url 文本**（即请求/响应里的字符串；解码再编码必须相同）。
- proof 绑定协议版本（域标签 + `protocol=2`）、邀请方与加入方身份、加入方名称/平台、会话 nonce，防止跨协议、跨设备或跨会话重放。auth 绑定邀请方名称/平台、同一 nonce、请求 proof（从而间接绑定全部请求字段），证明邀请方也持有邀请秘密。
- 比较 MUST 常量时间（`hmac::Mac::verify_slice` 或等价实现）；不得用普通字符串比较或提前返回泄露时序。

### 4.5 邀请会话：过期、限速、单次使用

邀请方为**每个**活动邀请维护会话：`createdAt`（epoch 秒）、邀请（含秘密）、`used` 标志、失败时间列表。

- **过期**：`expiresAt = createdAt + 600s`。仅当 `now < expiresAt` 时有效；`now >= expiresAt` 即过期（恰好 600 秒时过期）。过期/已用/限速/邀请方不匹配/proof 错误一律返回 403 `pairing_rejected`，不泄露具体原因。
- **限速**：滑动窗口 60 秒；窗口内失败计数 = 失败时间 `t` 满足 `t > now - 60` 的条数。`accept` 先剔除 `t <= now - 60` 的记录；若剩余 `>= 5`，直接 403，**即使 proof 正确**。失败尝试（邀请方不匹配或 proof 校验失败）追加当前时间；字段格式错误（400）、协议版本错误（426）与邀请方自身名称/平台非法（400）不计入、也不消费会话。
- **单次使用**：一次成功响应生成后 `used = true`，后续请求一律 403；成功前不重置失败计数。并发请求由宿主串行化会话处理（同一会话只允许一次成功）。
- 邀请方成功时记录对端 `{deviceId, deviceName, platform, grantedAt}` 并派生/保存链路材料（§5）；加入方验证响应 auth 后同样保存。之后不再需要邀请秘密，MUST NOT 持久化可再次配对的秘密副本（或至少使其不可用于新配对）；邀请秘密、长期密钥不得进入日志/崩溃报告/配置导出。

### 4.6 配对流程

**邀请方（A）**：生成 32 字节秘密与随机邀请 → 展示二维码 URI + 手动文本（同时可选 `PairInvite::to_uri/to_manual_text`）→ 运行会话（10 分钟、限速、单次）→ 收到 `POST /v2/pair` 请求后：
1. 校验 JSON 与字段格式；按会话规则检查 used/过期/限速；
2. 检查 `inviterDeviceId == 本机 deviceId`；
3. 计算并常量时间校验 proof；
4. 构造响应：用本机设备名/平台计算 auth，返回 200 JSON；
5. 记录对端信息与链路材料；不再下发 token。

**加入方（B）**：解析邀请（URI 或手动文本）→ 生成 32 字节 nonce → 构造并发送配对请求（候选链：发现端点 → 邀请初始地址；仅网络错误换候选；403/426 不换）→ 收到 200 响应后：
1. 校验 `protocol`、`inviterDeviceId`、`joinerDeviceId`、`nonce` 与本端请求一致，且邀请方名称/平台合法；
2. 用邀请秘密重算 auth 并常量时间比较；同时确认请求 proof 对邀请秘密有效；
3. 任一失败 → 403 `pairing_rejected`（本地按配对失败处理，不改既有链路/端点）；
4. 成功 → 派生链路材料 `LinkKeys`（§5），保存对端 `{deviceId, inviterDeviceName, inviterPlatform}`；若同一对设备已有 v1 链路，按 §10 停用 v1 链路。

配对本身不交换数据集；首次同步按正常合并协议进行。

---

## 5. 密钥派生与认证凭据

### 5.1 输入与排序

```
pairing_secret : 32 字节，来自邀请
device_a       : 邀请方 inviterDeviceId（小写 UUID）
device_b       : 加入方 joinerDeviceId（小写 UUID）
low, high      : 若 device_a < device_b 则 (device_a, device_b)，否则 (device_b, device_a)
                 # 比较为 Unicode 码点字典序；UUID 全为 ASCII，等价于字节/字典序
```

要求 `device_a != device_b` 且均为规范小写 UUID；否则拒绝（400）。方向**只由 `deviceId` 大小决定，与谁生成邀请/谁发起连接无关**。

```
link_salt = UTF-8("luma-pair-v2:" || low || ":" || high)
```

### 5.2 HKDF 派生标签

所有派生使用 **HKDF-SHA256**，输出 **32 字节**，info 为 UTF-8 字面量：

| 输出 | IKM | salt | info |
| --- | --- | --- | --- |
| `pair_key` | `pairing_secret` | `link_salt` | `luma-v2/pair-key` |
| `auth_low_to_high` | `pair_key` | `link_salt` | `luma-v2/auth/low-to-high` |
| `auth_high_to_low` | `pair_key` | `link_salt` | `luma-v2/auth/high-to-low` |
| `aead_low_to_high` | `pair_key` | `link_salt` | `luma-v2/aead/low-to-high` |
| `aead_high_to_low` | `pair_key` | `link_salt` | `luma-v2/aead/high-to-low` |

- 每个 HKDF 调用是完整的 Extract + Expand（`HKDF-SHA256(ikm, salt, info, L=32)`）；二次派生的 salt 仍是同一个 `link_salt`。
- 两阶段派生：`pair_key` 是长期链路材料，**只作为方向材料的 IKM**，不得直接用于 AEAD、认证或其它用途；四个方向材料用途互不复用。
- 每个方向有一把 32 字节认证凭据与一把 32 字节 AES-256-GCM 密钥。方向定义：`low-to-high` 表示发送方 `deviceId == low`；`high-to-low` 表示发送方 `deviceId == high`。
- 同一对设备的两次配对会产生不同 `pairing_secret`（邀请随机），因此产生不同链路材料；撤销/重新配对即替换全部方向材料。
- 秘密类型在内存中应尽快清零（Rust `zeroize`）；Debug/日志脱敏；不得输出密钥十六进制/base64。

### 5.3 校验向量

`docs/fixtures/protocol-v2/02-key-derivation.json` 给出固定 `pairing_secret`（`00 01 … 1f`）与两组设备 ID（包括邀请方 ID 较大/较小的反向排序案例）的 `link_salt`、`pair_key`、四个方向材料的 hex/base64url 与 `Authorization` 头值。三端实现必须逐字节一致。

### 5.4 `Authorization` 头与链路定位

- 头格式：`Authorization: Luma2 <base64url(auth_credential)>`，凭据为 32 字节规范无填充 base64url（43 字符）。
- 发送时：请求使用**请求发送方方向**的认证凭据；响应使用**响应发送方方向**（即请求方向的反向）的凭据。除 `/v2/pair` 外，所有 v2 请求与 2xx 响应 MUST 携带该头（含 `accepted=false` 的传输 announce 响应）。客户端 MUST 校验响应 `Authorization` 与期望方向凭据一致（常量时间）。
- 解析：头名 `Authorization` 由 HTTP 宿主处理；头值去首尾 OWS 后按空白分为恰好两个 token；方案名按 HTTP 语义大小写不敏感（`Luma2`/`luma2`/`LUMA2` 均可），发射时固定写 `Luma2` 与单个空格；凭据必须是规范 32 字节 base64url（填充、非规范尾比特、错误长度、额外 token 均非法）。
- 链路定位：v2 的 `Authorization` 不携带 `deviceId`。服务端在已配对链路表中，把提供凭据与每条链路期望的**对端→本端**方向认证凭据做常量时间比较，找到唯一匹配链路；无匹配 → 401 `unauthorized`。随后 AEAD 解密，并校验解密出的同步信封 `deviceId` 等于该链路对端 ID（不匹配 → 400 `bad_request`）；传输路径同样只在该链路上下文内操作会话。响应回给该链路对端时使用本端→对端方向的凭据与 AEAD 密钥。
- 401 的语义与候选链处理见 §3.5 与 §7.3。未知链路、撤销链路、错误方向凭据、缺失/畸形头统一 401，不泄漏细节。

---

## 6. AEAD 信封与 AAD

### 6.1 信封线格式

除 `/v2/pair` 外，所有 v2 请求与 2xx 响应体均为：

```json
{ "nonce": "<base64url 12 bytes>", "ciphertext": "<base64url ct || tag>" }
```

- 算法：**AES-256-GCM**；密钥为 §5 的 32 字节方向 AEAD 密钥；nonce 96 位（12 字节）；tag 128 位（16 字节），紧贴密文末尾（`ciphertext` 解码后 = 密文 || tag，长度至少 16）。
- `nonce` 与 `ciphertext` 为无填充规范 base64url；严格拒绝填充、非 URL 安全字符与非规范尾比特；未知 JSON 字段 MUST 忽略（前向兼容）。
- **nonce 每次请求/响应随机生成**（操作系统 CSPRNG，12 字节），**绝不复用**（同一方向密钥下 nonce 重用会破坏 GCM 安全性）。响应使用反向方向密钥，同样使用全新随机 nonce；不得复用请求的 nonce。
- 明文：`/v2/sync` 为同步信封 UTF-8 JSON；传输 announce/finish 及所有 2xx 控制响应为 UTF-8 JSON；`/v2/transfer/chunk` 请求为**原始字节**（不是 base64/JSON，省 33% 流量）。`/v2/transfer/chunk` 响应为 `{"ok":true}`。
- 成功状态码固定 200。所有非 2xx 响应为**明文 JSON** `{"error":"<code>"}`（§7），不套 AEAD；401/400 可能发生在无法解密或认证失败时。客户端不得把非 2xx 当加密信封解析。传输 `accepted=false` 仍是 200 + 加密的 JSON 响应。
- 解密顺序：**先校验 `Authorization`（认证），再解析信封形状、AEAD 解密**。认证失败不得进入解密/合并/传输状态变更。

### 6.2 AAD 构造

AAD 精确字节串（UTF-8，LF 分隔，**无尾随换行**）：

```text
luma-v2
POST
<request-target>
<low-to-high|high-to-low>
<request|response>
```

即：

```
AAD = UTF8("luma-v2\n" || "POST\n" || request_target || "\n" || direction || "\n" || kind)
```

- `request-target`：**完整 origin-form 请求目标，含查询串**，与 HTTP 请求行逐字节一致（例如 `/v2/sync`、`/v2/transfer/chunk?sid=<uuid>&seq=3`、`/v2/transfer/finish?sid=<uuid>`、`/v2/transfer/announce`）。不得归一化或重排查询参数；规范目标见 §7.1。
- `direction`：发送方的方向（`low-to-high` 或 `high-to-low`）。请求 AAD 用请求发送方方向；响应 AAD 用响应发送方方向（请求方向的反向）。
- `kind`：请求为 `request`，响应为 `response`。
- **响应的 AAD 使用它所应答请求的 method 与 request-target**（同一目标字节串），仅方向与 kind 变化。
- 任何 AAD 不一致（换路由、改查询串、换方向、把响应当请求、删改 `sid`/`seq`）都会导致 AEAD 认证失败 → 400 `decrypt_failed`。chunk 的 `seq` 因此天然受保护，防乱序/重放（接收端另有会话状态机）。

黄金向量 `03-aead.json` 给出每个典型请求/响应的 AAD 文本与十六进制、固定 nonce 下的密文、信封 JSON 与 `Authorization` 头值。固定 nonce 仅用于向量复现；生产代码 MUST 使用随机 nonce。

### 6.3 信封错误分类

| 场景 | 错误 |
| --- | --- |
| 信封 JSON 非法/缺字段、base64url 非法、nonce 长度 ≠ 12、ciphertext 长度 < 16 | 400 `bad_envelope`（不进入 AEAD） |
| AEAD 认证失败（错密钥/方向/AAD/密文被篡改/错误 nonce） | 400 `decrypt_failed` |
| 明文 JSON 无法解析或字段非法（解密成功后） | 400 `bad_request`（announce 为 `malformed_announce`） |
| 同步信封 `protocol != 2` | 426 `unsupported_protocol` |
| 同步信封 `deviceId` ≠ 已鉴权链路对端 | 400 `bad_request` |

---

## 7. HTTP 路由、错误与上限

### 7.1 路由与请求目标

所有 v2 路由只接受 `POST`；HTTP/1.1；无重定向、无代理、无 chunked 之外的未定义编码（宿主按 axum/hyper 正常支持）。路由表：

| 路由 | 方法 | `Authorization` | AEAD 信封 | 请求明文 | 200 响应明文 |
| --- | --- | --- | --- | --- | --- |
| `/v2/pair` | POST | 无 | 无 | 配对请求 JSON（§4.3） | 配对响应 JSON（§4.3） |
| `/v2/sync` | POST | `Luma2` 方向凭据 | 是 | 同步信封 JSON（§8.1，`protocol=2`） | 合并后的全量同步信封 JSON |
| `/v2/transfer/announce` | POST | `Luma2` 方向凭据 | 是 | announce JSON（§9.1） | `{accepted, reason?}` JSON |
| `/v2/transfer/chunk?sid=<uuid>&seq=<n>` | POST | `Luma2` 方向凭据 | 是 | 原始字节，`1..=1 MiB` | `{"ok":true}` |
| `/v2/transfer/finish?sid=<uuid>` | POST | `Luma2` 方向凭据 | 是 | `{}` | `{ok, path}` JSON |

请求目标校验顺序：

1. 目标为空、超过 2048 字节、不以 `/` 开头、含 `#`、含空白/控制字符（字节 `<= 0x20` 或 `0x7f`）→ 400 `bad_request`。
2. 路径不属于上表五个路径 → 404 `not_found`。
3. 已知路径但方法不是精确的 `POST` → 405 `method_not_allowed`。
4. `/v2/pair`、`/v2/sync`、`/v2/transfer/announce` 带任何 `?`（含空查询）→ 400 `bad_request`。
5. `/v2/transfer/chunk`：查询串必须恰好为 `sid=<uuid>&seq=<n>`，顺序固定；`sid` 为小写规范 UUID；`seq` 为规范十进制（`0` 或非零开头无前导零），`0..=2^64-1`；不得多/少/重复参数。
6. `/v2/transfer/finish`：查询串必须恰好为 `sid=<uuid>`（小写规范 UUID）；不得有其他参数。

不得接受 percent 编码的目标（路由参数均为 ASCII 安全字符）；目标校验失败发生在认证/解密之前。AAD 使用通过校验的原始目标字节串。`chunk_target(sid, seq)` 与 `finish_target(sid)` 为规范构造器。

### 7.2 错误响应与错误码

非 2xx 响应体为紧凑 JSON：`{"error":"<code>"}`，无额外字段；客户端 MUST 按 `code` 分类处理，不得依赖 HTTP reason phrase 或响应体文案。错误码封闭表：

| `error` | HTTP | 触发场景 |
| --- | --- | --- |
| `bad_request` | 400 | JSON/字段/邀请/目标/查询串非法；信封 `deviceId` 与链路不符；宿主内部参数错误 |
| `bad_envelope` | 400 | AEAD 信封形状/base64url/nonce/密文长度非法 |
| `decrypt_failed` | 400 | AEAD 认证失败（密钥/方向/AAD/nonce/密文） |
| `malformed_announce` | 400 | announce JSON 或字段格式非法（ID、sha256、name/mime 长度、类型、size 非整数等） |
| `unknown_session` | 400 | chunk/finish 的 `sid` 不存在或已结束/作废 |
| `bad_chunk` | 400 | 空 chunk、>1 MiB、`seq` 不等于下一序号、chunk 超过声明剩余字节数；会话作废 |
| `unauthorized` | 401 | 缺少/畸形 `Authorization`、方向凭据错误、未知/已撤销链路 |
| `pairing_rejected` | 403 | 配对 proof 错误、邀请方不匹配、会话过期/已用/限速；加入方验证响应失败 |
| `not_found` | 404 | 未知路径 |
| `method_not_allowed` | 405 | 已知路径但方法非 POST |
| `checksum_mismatch` | 410 | finish 时 SHA-256 或已写字节数与声明不符；会话作废 |
| `payload_too_large` | 413 | HTTP 请求体/明文超过宿主硬上限（§7.3） |
| `unsupported_protocol` | 426 | 配对请求 `protocol != 2`、同步信封 `protocol != 2`、邀请 `v != 2`（本地解析） |
| `internal_error` | 500 | 随机源/加密/宿主内部失败（不得泄露内部细节） |

传输 announce 的 `accepted=false` 不是 HTTP 错误，而是 200 + AEAD 加密的 `{accepted:false, reason:"<code>"}`；`reason` 封闭表：

| `reason` | 含义 |
| --- | --- |
| `receiving_disabled` | 接收开关关闭 |
| `size_out_of_range` | `size > 4 GiB` |
| `not_enough_space` | 可用磁盘空间小于声明 `size` |
| `cannot_create_temp` | 无法在接收目录创建临时文件 |

**401 处理**：不换候选、不重试；删除该链路材料、停止向该对端发送/接收，提示重新配对；不得自动回退 v1 或旧端点信任。同步路径与传输路径一致。

### 7.3 硬上限（宿主 MUST 执行）

核心 crate 暴露以下常量（`luma_sync::limits` / `transfer` / `route`），宿主必须在读取/解密前强制：

| 项 | 上限 | 处理 |
| --- | --- | --- |
| 请求目标 | 2048 字节 | 400 `bad_request` |
| `Authorization` 头值 | 128 字节 | 401 `unauthorized` |
| `/v2/pair` 请求体（明文） | 8 KiB | 413 `payload_too_large` |
| `/v2/sync` 解密后明文 | 4 MiB | 413 `payload_too_large`（解密前可先按 AEAD/base64url 上限挡体） |
| 传输控制明文（announce/finish 请求、所有控制响应） | 8 KiB | 响应侧超限按 500 `internal_error`；请求侧按 413 或具体校验错误 |
| chunk 明文 | 1 MiB；且非空 | 超限/空 → 400 `bad_chunk` |
| 单个文件/文本 | 4 GiB（`4,294,967,296` 字节） | announce `accepted=false, reason=size_out_of_range` |
| announce 原始 `name` | 1024 UTF-8 字节 | 400 `malformed_announce` |
| announce `mime` | 255 UTF-8 字节 | 400 `malformed_announce` |
| 接收文件名 | 180 Unicode 码点（净化/截断后） | 截断（§9.4） |
| 残留临时文件 | 24 小时（启动清理，严格 `>`） | 删除 `.tmp-*` |
| Windows 完整路径（接收） | 259 UTF-16 码元 + NUL = 260 传统 MAX_PATH | 截断文件名或使用长路径前缀；见 §9.4 |

宿主还必须设置并执行**有界**资源限制：并发连接数（例如 ≤32）、请求头总大小（例如 ≤16 KiB，超限 413）、读取请求头/体与写入响应的单步超时（例如 10 秒）以及同步/传输处理总时限。任何超限都不得导致无界内存分配或无限等待。宿主可接受比上表更小的内部限制，但不得放宽协议上限（例如允许 >4 GiB 文件、>1 MiB chunk），否则与三端行为不一致。

---

## 8. 同步信封与合并

### 8.1 信封结构

v2 线上同步信封 `protocol` MUST 为 `2`。数据集结构与 v1 完全相同：

```jsonc
{
  "protocol": 2,
  "deviceId": "本端 UUID",
  "deviceName": "Windows PC",
  "platform": "macos" | "windows" | "android" | "<未知值保留>",
  "appVersion": "2.0.1",
  "syncedAt": 1765432100.5,
  "transferPort": 47821,                 // 可选：本端监听端口提示（1..=65535，省略=未知）
  "datasets": {
    "<datasetKey>": {
      "records": [
        {
          "id": "记录 id（字符串）",
          "deviceId": "最后修改此记录的设备 UUID",
          "updatedAt": 1765432000.25,     // epoch 秒，Double，毫秒精度
          "deletedAt": null,              // 墓碑时间戳；null=存活
          "payload": { }                  // 数据集业务字段（沿用 v1 §5；按记录整体取值）；墓碑 MUST 为 {}
        }
      ]
    }
  }
}
```

字段规范：

- 时间戳为 epoch 秒的 JSON number（Double，毫秒精度）；`updatedAt` 必须为有限数。`syncedAt` 仅为发送时刻展示/调试，不参与合并。
- `platform` 已知取值 `macos`/`windows`/`android`（Windows 支持全部数据集）；未知字符串 MUST 原样接受并保留，不得用于授权或拒绝。`platform` 不参与合并胜负。
- `transferPort` 可选：缺失=未知；若出现必须是 `1..=65535` 的 JSON 整数（本规范 DTO 用 `Option<u16>`；`0`、越界、非整数或字符串导致解码失败 400 `bad_request`）。它表示本端当前监听端口提示（v2 中同步与传输共用端口），用于对端刷新端点缓存；不参与合并。信封头部所有字段均不参与合并比较。
- 不认识的顶层字段、datasetKey、记录内字段与 payload 字段：MUST 忽略（顶层/记录未知字段不必回传）；payload 内未知字段 MUST 原样保留；未知 datasetKey MUST 参与合并与透传（不得丢弃）。
- `payload` 为 JSON 对象（各 dataset 字段沿用 v1 表：`calendar.events`、`weather.locations`、`weather.dataSource`、`stocks.watchlist`、`stocks.colorTheme`、`stocks.dataSource`、`twofactor.accounts`、可选 `twofactor.secrets`；字段语义与 v1 §5 相同）。实现按通用 JSON 值保留 payload，以兼容未知字段/未来扩展。
- 墓碑（`deletedAt != null`）：发送端 MUST 写 `payload: {}`；合并与规范形把任何墓碑 payload 视为 `{}`（§8.3），清理时只按 `updatedAt` 与 `deletedAt`。
- 同步的 `deviceId` 在鉴权后必须等于链路对端设备 ID（否则 400 `bad_request`）；`deviceName`/`appVersion` 仅展示。
- 缺失 `datasets` 字段按空对象处理；缺失 `deletedAt` 视为 `null`；缺失 `payload` 视为 `{}`；其他缺失必填字段解码失败 → 400 `bad_request`。`protocol != 2` → 426 `unsupported_protocol`。

### 8.2 合并算法（规范性）

`merge(local, remote, nowSeconds) -> merged`：

```
merged 的头部字段 = local 原样（protocol/deviceId/deviceName/platform/appVersion/syncedAt/transferPort）
merged.datasets = {}
for key in (local.datasets.keys ∪ remote.datasets.keys):          # 顺序无关
  if key ∉ local.datasets:   combined = remote.datasets[key]       # 缺 dataset：不逐记录合并，内容/顺序原样保留
  elif key ∉ remote.datasets: combined = local.datasets[key]        # 同上
  else:
    localById  = { r.id -> r (同侧重复 id 时后者覆盖) for r in local.records }
    remoteById = { r.id -> r (同上) for r in remote.records }
    records = []
    for id in sorted(keys(localById) ∪ keys(remoteById), 按 Unicode 码点升序):
      l = localById[id]; r = remoteById[id]
      records.push( (l==nil) ? r : (r==nil) ? l : winner(l, r) )
    combined = { records }
  merged.datasets[key].records = [rec for rec in combined.records
                                  如果 rec.deletedAt == null 或 rec.updatedAt >= nowSeconds - 30天]
```

- **头部保留 local** 原样（与 v1 一致）。v2 线上要求 `protocol=2`；`merge` 函数本身对 `protocol` 透明（保留 local 值），以便直接复用 v1 共享 fixtures（`protocol=1`）校验合并语义。
- **缺失 dataset 原样透传**：只在一端存在的 dataset 不做逐记录比较/排序，记录内容与顺序原样保留；随后**同样**执行 30 天墓碑清理（与 v1 Swift/Kotlin 实现一致）。这是对“原样透传”的精确边界：仅清理过期墓碑，存活记录与新鲜墓碑不变。
- **两端都有的 dataset**：按 id 取并集，逐 id 决胜，结果按 id 的 **Unicode 码点升序**（UTF-8 字节序等价；常见 ASCII/UUID id 与字典序一致）排序。单侧重复 id 视为非法输入；实现按后者覆盖，不保证规范语义。
- **30 天清理**：`cutoff = nowSeconds - 2,592,000`（`30 * 24 * 3600` 秒）。仅丢弃 `deletedAt != null` 且 `updatedAt < cutoff` 的记录（**严格小于**；`updatedAt == cutoff` 保留）。存活记录永不因时间被清理。清理应用于结果中的每个 dataset（包括透传 dataset）。两端各自清理，轻微时钟偏移无害。
- **墓碑与复活**：删除后再添加时新记录 `updatedAt` 更大，自然胜过墓碑，无需特判。删除 2FA 账户且密钥同步开启时两个 datasetKey 都产生墓碑（沿用 v1 语义）。
- 幂等：`merge(A, merge(A, B), now) == merge(A, B, now)`。除第三层规范 payload 文本完全相同的平局（保留 `local`，见 §8.3）外，`merge(A, B, now).datasets == merge(B, A, now).datasets`（规范形比较）。头部按 local 保留，因此完整信封与输入顺序有关仅体现在头部字段。
- 服务端语义（v2 对称）：接收方在存储事务内把收到的远端快照与**当时本地最新状态**合并、写入并生成响应（合并结果全量信封）；发起方收到响应后再对**自己当前状态**做一次合并并应用，不直接把响应覆盖本地。因此合并期间本地的新修改不会被旧快照覆盖。每对设备串行化出站同步；不同对端可并行；存储写入串行。全量快照与 LWW 幂等保证重复/并发请求收敛。

### 8.3 决胜规则与规范 JSON（LCJ2）

`winner(l, r)` 完全确定：

1. `updatedAt` 数值大者胜；
2. 相等 → `deviceId` 按 **Unicode 码点字典序**大者胜（UUID 为 ASCII 小写，等价字节序）；
3. 再相等 → **规范 payload 文本**按码点/UTF-8 字节字典序大者胜（`>=` 时保留 `local`）。只比较 payload，不比较记录头；墓碑视为 payload = `{}`。

规范 payload 文本使用 **Luma Canonical JSON v2（LCJ2）**：

- 紧凑 JSON，无任何非必要空白；数组保持原顺序；
- 对象键按 **Unicode 码点（scalar value）升序**递归排序；
- 字符串：仅转义 `"` → `\"`、`\` → `\\`，U+0008/09/0A/0C/0D 用 `\b`/`\t`/`\n`/`\f`/`\r`，其余 U+0000..U+001F 用 `\u00xx`（小写十六进制）；其它字符（含 `/`、DEL、非 ASCII、emoji）原样输出 UTF-8；
- 数字：所有 JSON 数字视为 IEEE-754 binary64；输出 ECMAScript `Number::toString` 的最短往返十进制格式（等价 RFC 8785 数字序列化，本实现用 `ryu-js`）：`-0`/`0` → `0`，`1.0` → `1`，`1.5` → `1.5`，`1e20` → `100000000000000000000`，`1e21` → `1e+21`，`1e-6` → `0.000001`，`1e-7` → `1e-7`；JSON 整数超过 2^53 时按 binary64 舍入后输出；非有限数不是合法 JSON（规范形函数防御性输出 `null`）；
- 布尔/`null` 按标准字面量；空对象 `{}`、空数组 `[]` 无空格。

字典序示例（用于避免直觉错误）：

- `{}` > `{"k":1}`（在 `{` 后 `}`(125) > `"`(34)），因此空 payload 的墓碑在该层可胜过任意非空 payload 的存活记录（仅当 updatedAt 与 deviceId 都相等）。
- `{"a":10,"b":1}` < `{"a":9,"b":1}`（字符串比较 `'1' < '9'`，不是数值比较）。
- `{"b":1,"a":1}` 的规范形是 `{"a":1,"b":1}`，与 `{"a":2}` 比较时后者胜。
- `{"z":2,"é":1}` < `{"z":2,"ê":1}`（码点 `é`=U+00E9 < `ê`=U+00EA）。
- 若第三层规范 payload 文本仍完全相同，两记录在该规则下视为平局，实现保留 `local`（`>=`）；这仅可能在同设备同毫秒双写且规范 payload 相同时发生（v1 同样如此）。

**v1 兼容说明**：v1 规范只说“规范 JSON”，Swift 与 Kotlin 对数字字面量格式并不完全一致（Kotlin 保留原始字面量，Swift 重格式化），该层在 v1 实际不可达（同设备同毫秒双写）。v2 冻结 LCJ2（尤其数字格式）以消除歧义；v1 全部共享 fixtures 在 v2 引擎下仍通过（它们不依赖数字平局）。Mac/Android 实现 v2 时必须按 LCJ2 重写平局规范化，而不是复用 v1 的本地格式化细节。

**信封规范形**：对完整信封应用 LCJ2，且把所有墓碑 payload 归一为 `{}`、`transferPort` 缺失时省略。用于比较/黄金向量/诊断，不用于 AEAD 明文（AEAD 明文只要求是合法 UTF-8 JSON，键序与空白任意；`encode_json` 的紧凑序列化供参考）。`docs/fixtures/protocol-v2/05-sync-envelope.json` 给出规范信封、payload 规范化示例与 v2 合并用例。

### 8.4 与 v1 fixtures 的复用

`docs/fixtures/sync/*.json`（11 个，`protocol=1`）是 v1/v2 共同的合并语义基准；v2 实现 MUST 直接读取原文件（不得复制/修改）断言 `merge(local, remote, max(syncedAt)+86400) == merged`，按模型/规范形比较（忽略 JSON 键序与空白）。v2 新增合并行为（`protocol=2`、LCJ2 数字/对象平局、透传清理边界等）由 `docs/fixtures/protocol-v2/05-sync-envelope.json` 补充。

---

## 9. 文件与文本传输

两台已配对设备之间直接收发，不经第三台转发；复用 v2 的成对鉴权、方向凭据/AEAD 密钥、AAD 与端点规则。传输进行中固定端点；只有 `announce` 阶段网络错误可按候选链回退（§3.5）。

### 9.1 announce

请求明文（AEAD 加密）为 UTF-8 JSON：

```json
{
  "id": "<小写 UUID>",
  "kind": "file" | "text",
  "name": "报告 v2:final?.pdf",
  "size": 12,
  "mime": "application/pdf",
  "sha256": "<64 位小写十六进制>"
}
```

- `id`：小写规范 UUID；同时作为会话 id 与临时文件后缀。
- `kind`：`file` 或 `text`。
- `name`：展示标题/文件名；UTF-8 原始字节 ≤1024；可为空；接收端按 §9.4 净化。
- `size`：**非负整数**内容字节数（0..=4 GiB）；`text` 为 UTF-8 字节数；非整数/负数/溢出 JSON 解码失败 → 400 `malformed_announce`。
- `mime`：UTF-8 字节 ≤255；仅提示，可为空；接收端不得据此执行/打开内容。
- `sha256`：内容 SHA-256，**64 位小写**十六进制；大写/长度错误 → 400 `malformed_announce`。
- `id` 非小写 UUID、`kind` 非枚举、`name`/`mime` 超长、JSON 字段类型错误或缺失 → 400 `malformed_announce`。未知 JSON 字段 MUST 忽略（前向兼容）。

announce 判定顺序（接收端纯逻辑状态机；宿主负责实际磁盘/临时文件）：

1. 元数据格式校验 → 失败 400 `malformed_announce`（不建会话）；
2. `size > 4 GiB` → 200 `accepted=false, reason="size_out_of_range"`；
3. 若存在同 `id` 的**进行中**会话 → 200 `accepted=true`（幂等：返回原判定，**不重置**已写字节/下一序号；不重新检查接开关/磁盘）；
4. 接收开关关闭 → `accepted=false, reason="receiving_disabled"`；
5. `available_bytes` 可知且 `size > available_bytes` → `accepted=false, reason="not_enough_space"`（`size == available` 接受）；
6. 无法创建临时文件 → `accepted=false, reason="cannot_create_temp"`；
7. 否则接受：在接收目录预创建 `{destDir}/.tmp-<id>`，会话 `written=0, next_seq=0`，计算流式 SHA-256。

成功响应均为 200 + AEAD 加密 JSON：`{"accepted":true}`（**省略 `reason`**）或 `{"accepted":false,"reason":"<稳定 reason 代码>"}`。`finish`/作废后同 `id` 再次 announce 视为新传输。

### 9.2 chunk

`POST /v2/transfer/chunk?sid=<id>&seq=<n>`；请求明文为**原始字节**（不套 JSON/base64），响应明文为 `{"ok":true}`。

- 会话查找：`sid` 不存在/已结束 → 400 `unknown_session`（不改变其他会话）。目标查询串缺失/畸形在路由阶段已 400 `bad_request`。
- 判定顺序：
  1. 明文为空或长度 >1 MiB → 400 `bad_chunk`，**作废会话**（删除 `.tmp-<id>`）；即使已写满 `size`，空块/超长块仍按此规则作废；
  2. 若 `written >= size`（已写满）→ 忽略该 chunk，返回 `{"ok":true}`（不检查 `seq` 与内容，不写盘）；
  3. `seq` 必须精确等于会话 `next_seq`（从 0 起严格递增）→ 否则 400 `bad_chunk`，作废会话；
  4. 明文长度 > `size - written`（超过声明总大小）→ 400 `bad_chunk`，作废会话（防止 finish 静默截断）；
  5. 追加写入临时文件、喂入流式 SHA-256、`written += len`、`next_seq += 1`，返回 `{"ok":true}`。
- 协议只上限单块 1 MiB，不要求每块固定 1 MiB；最后一块可更小。允许任意合法分块大小（包括 1 字节块）。
- 任意失败（`bad_chunk`）必须作废整个会话（删除临时文件），客户端不得继续使用该 `sid`；需要重新 announce。

### 9.3 finish

`POST /v2/transfer/finish?sid=<id>`；请求明文为 `{}`（JSON 空对象）；成功响应明文：

```json
{ "ok": true, "path": "C:\\Users\\luma\\Downloads\\Luma\\report.txt" }
```

- 会话查找：不存在/已结束 → 400 `unknown_session`。
- 先移除会话（无论结果如何，本 `sid` 生命周期结束），流式 SHA-256 终结：
  - 已写字节数必须等于 `size`，且 SHA-256 十六进制（小写）必须等于 announce 的 `sha256`；
  - 任一不符 → 410 `checksum_mismatch`，删除临时文件；`size` 与实际字节不符同样按校验失败处理（不静默截断/补零）。
- 校验通过：按 §9.4 计算净化去重后的最终文件名；将临时文件在同一目录**原子改名**（`rename`）为最终文件；失败删除临时文件并返回 500 `internal_error`（不得留下看似完整的最终文件）。
- `path` 是接收端本地路径，仅供展示；发送端不得据此自动访问/导航。`ok` 恒为 `true`（失败走非 2xx 错误响应）。
- 会话超时/宿主失败时宿主应删除 `.tmp-*`；启动时清理修改时间超过 **24 小时**（严格 `> 86400s`）的 `.tmp-*` 残留。

### 9.4 接收命名（Windows 规范）

v2 的线格式不因接收端操作系统改变；以下规则是 **Windows 接收端 MUST 执行**的命名/清洗规范，并提供跨平台一致的可测试纯函数（`luma_sync::transfer`）。其它平台可以沿用相同实现以保证行为一致，或采用更严格规则，但不得允许路径穿越或覆盖已有文件。

**接收目录**：Windows 为系统 Downloads 已知文件夹下的 `Luma` 子目录；临时文件与最终文件位于同一目录。

**文件名净化 `sanitize_windows_file_name(raw)`**，按顺序：

1. 把 `< > : " / \ | ? *` 每个字符替换为 `-`；其中 `:` 同时消除 NTFS 备用数据流（ADS）语法，`/` `\` 消除路径分隔符与 `..` 穿越可能；
2. 删除控制字符（Unicode 类别 Cc：C0 `U+0000..U+001F`、DEL `U+007F`、C1 `U+0080..U+009F`）与行/段落分隔符 `U+2028`、`U+2029`；保留其它 Unicode（含 emoji、中文）；
3. 去首尾空白；再去结尾的点 `.` 与空白（Windows 不允许正常文件名以点/空格结尾）；
4. 若为空 → `unnamed`；
5. 按 **Unicode 码点**截断到 180 个；再次去结尾的点/空白，若为空 → `unnamed`；
6. 若基名命中**保留设备名**（见下）→ 前缀 `_`（如 `CON` → `_CON`、`con.txt` → `_con.txt`），再保证 ≤180 码点且非空；
7. 返回最终名。

**Windows 保留名**（大小写不敏感；取第一个 `.` 之前的基名，并忽略基名末尾空格后判断）：

`CON`、`PRN`、`AUX`、`NUL`、`CONIN$`、`CONOUT$`、
`COM1`…`COM9`、`LPT1`…`LPT9`、
`COM¹`、`COM²`、`COM³`、`LPT¹`、`LPT²`、`LPT³`（上标数字 U+00B9/U+00B2/U+00B3）。
例：`Aux .log` → `_Aux .log`；`COM0`、`COM10`、`LPT0` 不是保留名；`_CON` 不是保留名。

**最终落盘名**：

- `kind=file`：`sanitize_windows_file_name(name)`。
- `kind=text`：先净化标题；若**没有扩展名**（最后一个 `.` 不在位置 0 且后跟至少 1 个字符才算有扩展名；`.bashrc`、`. ` 结尾不算），追加 `.txt`；已有扩展名保留（`note.md` → `note.md`）。追加后仍须 ≤180 码点：截断 stem 并去结尾点/空白（空 stem 回退 `unnamed`）。空标题 → `unnamed.txt`。文本内容 MUST 为合法 UTF-8（发送端保证），接收端可存为字节并校验/展示。

**重名去重 `deduplicate_windows_file_name(existing, candidate)`**：

- 以 **Unicode 小写映射**（`to_lowercase()` 语义）做大小写不敏感比较（Windows NTFS 大小写不敏感；完整 Unicode case folding 未覆盖的组合如 `ß` vs `SS` 由宿主按系统规则额外处理，但不得覆盖已有文件）；`candidate` 已净化/确定落盘名。
- 若候选名未被占用直接返回；否则按 `stem (2).ext`、`stem (3).ext`… 递增（`n` 从 2 起）。扩展名按最后一个 `.`（不在位置 0、后面非空）切分：`archive.tar.gz` → `archive.tar (2).gz`；无扩展名（`noext`、`.bashrc`、`a.` 的净化结果）在整个名字后追加 ` (n)`：`.bashrc` → `.bashrc (2)`。
- 每个候选名仍须 ≤180 码点：截断 stem（去结尾点/空白；若无空间则截断完整候选），并确保不在已有集合中；循环上界与已有集合大小相关，保证终止。已有集合按实际目录项（含大小写不同）构造，宿主还需处理并发创建（原子创建/独占打开，冲突重试）。
- 示例：已有 `Report.pdf`，候选 `report.PDF` → `report (2).PDF`；已有 `a.txt`、`a (2).txt`，候选 `a.txt` → `a (3).txt`。

**路径长度**：Windows 接收端 MUST 保证写入路径不超过传统 `MAX_PATH`（260 个 UTF-16 码元，含结尾 NUL）或显式使用 `\\?\` 长路径前缀并确保路径组件合法。提供纯函数 `sanitize_windows_file_name_for_directory(raw, directory)`：先净化；若 `目录\文件名` 超过 260 UTF-16 码元（`windows_path_utf16_units`），在预算内截断文件名——优先保留扩展名（`ext_utf16 + "."` 与至少 1 个 stem 码元能放下时保留），否则直接截断全名；去结尾点/空白；结果仍非空。目录本身已占满预算时函数原样返回净化名，由宿主决定使用长路径前缀或拒绝。Unicode 截断不得拆分 UTF-16 代理对（按 `char` 处理）。

**其它接收安全**：不得把对端 `name` 当作路径使用；不得沿 `path` 覆盖已有文件（去重）；临时文件/最终文件同目录原子改名；finish 失败删除临时文件；不得执行/自动打开接收内容；`finish` 的 `path` 仅展示。

### 9.5 文本与文件消息汇总

| 消息 | 路由 | 明文 | 成功响应（加密） |
| --- | --- | --- | --- |
| announce | `POST /v2/transfer/announce` | `{id,kind,name,size,mime,sha256}` | `{accepted, reason?}` |
| chunk | `POST /v2/transfer/chunk?sid=<uuid>&seq=<n>` | 原始字节 `1..=1 MiB` | `{"ok":true}` |
| finish | `POST /v2/transfer/finish?sid=<uuid>` | `{}` | `{ok:true, path}` |

文件与文本共用同一状态机与上限；`kind=text` 仅影响 `size` 语义（UTF-8 字节数）、展示与落盘 `.txt` 规则。双端各自持久化传输记录（仅本地 UI 展示，不同步）。失败不静默：发送端在 UI/记录中标注失败原因（含 401 提示重新配对）；接收端错误码见 §7.2。文本片段不写系统剪贴板属于各端 UI 行为，不影响线协议。

---

## 10. 与 v1 共存、迁移及边界

- v1 的 `/v1/*`、`_luma._tcp`、邀请 `v=1`、同步信封 `protocol=1`、配对与密钥派生（`luma-sync-v1` / `luma-aead-v1`）、token 格式全部冻结；升级后的 Mac 与 Android 保留 v1，既有 Mac↔Android 配对继续可用。Windows 首期只实现 v2，不实现 v1 服务端，不冒充 `role=mac`；未升级的 Mac/Android 无法与 Windows 直连。
- Mac/Android 各自维护多链路对端表：旧 v1 配对迁移为一条 v1 链路；v2 配对追加独立链路（不同对端、不同密钥/凭据）。同一对设备若要都走 v2，需其中一端升级后用 v2 重新配对（Mac 展示邀请、Android 扫码或手动粘贴，反之亦可）。**v2 链路验证成功后停用同一对设备的 v1 链路**，避免双通道重复同步；v2 撤销不会回退到旧 v1 信任，也不得用旧 v1 密钥复活。
- v1 与 v2 的发现、路由、密钥、token、端点缓存相互独立；不得把 v1 TXT/邀请/信封当 v2 解析，也不得把 v2 密钥用于 v1。双栈设备可同时广播 `_luma._tcp` 与 `_luma2._tcp`，各自指向实际可用的服务。
- 新功能只在 v2 增加；v1 只修安全问题，不再加数据集或角色。v2 的 dataset 结构与合并结果保持 v1 语义；v1 共享 fixtures 必须继续全部通过（本仓库 Rust 测试直接读取 `docs/fixtures/sync/`）。
- 数据只沿已配对链路直接同步；没有直连链路的设备不保证经第三台设备传递数据。任何两条链路之间不共享密钥、凭据、端点缓存或同步数据。

---

## 11. 安全考量与已知限制

- **可信局域网**：明文 HTTP 上的 `Authorization` 与请求目标可被局域网内主机观察/篡改；载荷由 AES-256-GCM 保护，但元数据（路由、`sid`/`seq`、时序、端点）可见。v2 不把该边界升级成公网安全传输；公网使用需要另立传输层（如 TLS/Noise）设计，不在本期。
- **发现不可信**：TXT/实例名/SRV 可被伪造。`id` 匹配只用于路由；真正授权靠方向凭据与 AEAD。不得向未通过私网校验的地址发送；不得跟随重定向/使用系统代理。
- **配对秘密**：只经二维码/手动文本传递；不写入 TXT、不随请求发送。证明绑定协议域、双方 ID、加入方名称/平台与随机 nonce；邀请会话 10 分钟、单次成功、60 秒内最多 5 次失败（滑动窗口）。邀请秘密仅用于一次配对；成功后只保留派生链路材料，不保留可用于新配对的秘密副本。屏幕/剪贴板侧信道（截屏、肩窥）不在协议防护范围。
- **密钥分离**：pair key 仅作 HKDF IKM；两个方向分别有独立的认证凭据与 AEAD 密钥；禁止跨方向/跨用途复用。方向按设备 ID 排序而非邀请方/发起方，避免角色混淆与反射。密钥内存及时清零、Debug 脱敏、不得入日志/崩溃报告/导出包。
- **nonce**：每消息 12 字节随机，OS CSPRNG；同一方向密钥下绝不重用。实现不得用时间戳/计数器代替随机源（除非另立持久化防回退计数器并纳入规范）。固定 nonce 的确定性加密 API 仅用于测试/黄金向量，不得在生产路径使用。
- **AAD**：绑定协议域、方法、完整请求目标（含 `sid`/`seq`）、方向、请求/响应种类；AAD 错配即认证失败。响应 AAD 复用请求目标，方向反向、种类 `response`。不要只对路径做 AAD（会丢失查询串保护）。
- **认证顺序**：先校验 `Authorization`（常量时间）再解密；认证失败不得触发解密结果错误信息或状态变更。401 统一不泄露具体原因；撤销立即生效（服务端删除链路后任何旧凭据失效）。
- **重放/重复**：同步采用全量快照 + LWW 幂等合并，旧快照重放不会覆盖更新的记录（但持有链路密钥的攻击者可发起合法同步；链路密钥即信任边界）。chunk 的 `seq` 受 AAD 保护并由接收端状态机强校验；finish 单次消费会话；announce 对进行中 id 幂等；同 id 新传输需等 finish/作废。配对 proof 绑定随机 nonce 与会话单次使用，无需持久化重放缓存（会话级防护；MitM 可造成 DoS）。
- **资源限制**：宿主必须执行 §7.3 的请求目标/头/体/明文/并发/超时上限；核心状态机对 chunk 长度、序号、声明大小、文件名长度、路径预算做显式边界检查，零 panic；任何失败都要清理会话临时文件，不留下半写最终文件。
- **文件接收**：净化 + 保留名 + 结尾点/空格 + ADS 冒号 + 大小写不敏感去重 + 路径预算；临时文件与最终文件同目录原子改名；不覆盖已有文件；不自动执行/打开内容；磁盘不足/无权限在 announce 阶段拒绝或 finish 阶段失败并清理。
- **已知限制（本期）**：本 crate 只实现协议核心（类型、纯函数、状态机、测试），不包含 axum/HTTP 服务、Tokio 运行时、DNS-SD 平台绑定、DPAPI 密钥存储、文件系统 I/O 或 CPUI 界面；Mac/Android 的 v2 双栈实现尚待落地；真实跨设备发现、三端互操作与 Windows 真机验收需后续端到端测试。大小写去重采用 Unicode 小写映射；主机名端点需宿主解析后二次私网校验；`payload` 按通用 JSON 值保留而不做 dataset 业务校验；数字平局规范采用 LCJ2（见 §8.3 的 v1 兼容说明）。

---

## 12. 黄金向量与一致性测试

### 12.1 文件清单（`docs/fixtures/protocol-v2/`）

| 文件 | 内容 | Rust 测试覆盖 |
| --- | --- | --- |
| `00-constants.json` | 协议版本、路由、标签、上限、错误码表、拒绝原因、黄金文件清单 | 常量/错误表逐项比对 |
| `01-pairing.json` | 固定秘密与 nonce 的邀请 URI/手动文本、proof/auth transcript 与 HMAC、请求/响应 JSON、会话时刻、非法邀请 | 构造/解析/证明/认证/会话/拒绝 |
| `02-key-derivation.json` | 两组设备 ID（邀请方 ID 较小与较大）的 salt、pair key、4 个方向材料、Authorization 头 | 逐字节派生校验、顺序无关 |
| `03-aead.json` | 7 个典型请求/响应的 AAD、固定 nonce 密文、信封 JSON、Authorization；篡改必须失败 | 逐字节加密/解密/篡改/方向错误/明文重编码 |
| `04-authorization.json` | 两个方向的头值、可接受变体、拒绝列表、跨方向拒绝 | 头生成/解析/常量时间校验边界 |
| `05-sync-envelope.json` | v2 信封规范形、LCJ2 payload 向量、4 个 v2 合并用例（透传/清理边界/平局/Unicode 与数字）、不支持协议 | 规范形逐字符、合并结果/幂等/交换律 |
| `06-transfer.json` | announce/响应/finish 消息、规范目标、SHA-256、5 个状态机场景、拒绝与畸形 announce、Windows 净化/落盘名/去重/路径预算 | DTO 往返、状态机驱动、命名逐项 |
| `07-discovery.json` | TXT wire hex、实例名、匹配用例、局域网地址边界、候选链/去重/优先级、非法 TXT wire | TXT 编解码/匹配、IP 判定、候选链、优先级 |

另有 **v1 合并 fixtures**：`docs/fixtures/sync/*.json`（11 个，禁止修改），由 `windows/crates/luma-sync/tests/merge_fixtures.rs` 直接读取全部文件验证。

### 12.2 测试入口

```
cd windows
cargo test -p luma-sync
```

- `tests/merge_fixtures.rs`：全部 v1 共享 fixtures、头部保留、幂等、dataset 交换律。
- `tests/golden_vectors.rs`：全部 v2 黄金向量逐项校验；检查黄金目录与清单一一对应，防止新增文件未被读取。
- `tests/protocol_coverage.rs`：不依赖向量的边界与性质测试（原语 KAT、随机 nonce、信封形状、路由畸形、会话过期/限速/单次、邀请边界、合并清理边界/排序/决胜、传输块边界/上限/策略、Windows 命名/路径预算、TXT/端点边界）。
- `src/` 内联单测：LCJ2 数字/字符串/对象排序细节；`lib.rs` doctest 覆盖“邀请→配对→派生→AEAD→合并”最小流程。

`windows/tests/protocol/README.md` 记录共享一致性测试入口、向量清单与三端对齐要求。Mac/Android 实现 v2 后，应读取同一组 `docs/fixtures/protocol-v2/*.json` 与 `docs/fixtures/sync/*.json`，对**字节级契约**（transcript、HMAC、HKDF、AAD、密文、TXT wire、LCJ2、命名结果）逐字节比较，对**JSON 契约**（配对请求/响应、信封、消息 DTO）按解析后的语义比较（键序/空白不敏感）。新增向量三端同步提交。

### 12.3 快速参考（必须逐字节一致的标签）

| 项 | 精确值 |
| --- | --- |
| AAD 域标签 | `luma-v2` |
| AAD 布局 | `luma-v2\nPOST\n<target>\n<direction>\n<request\|response>`（无尾随换行） |
| 方向标签 | `low-to-high`、`high-to-low` |
| HKDF salt | `luma-pair-v2:<low>:<high>` |
| HKDF info | `luma-v2/pair-key`、`luma-v2/auth/low-to-high`、`luma-v2/auth/high-to-low`、`luma-v2/aead/low-to-high`、`luma-v2/aead/high-to-low` |
| proof 域标签 | `luma-v2/pair-proof` |
| auth 域标签 | `luma-v2/pair-auth` |
| 认证方案 | `Luma2` |
| 手动邀请首行 | `luma-pair-v2` |
| 邀请 URI 前缀 | `luma://pair?` |
| DNS-SD 服务 | `_luma2._tcp` / `_luma2._tcp.` |
| 路由 | `/v2/pair`、`/v2/sync`、`/v2/transfer/announce`、`/v2/transfer/chunk`、`/v2/transfer/finish` |
| 错误码 | 见 §7.2（14 项） |
| 传输拒绝原因 | `receiving_disabled`、`size_out_of_range`、`not_enough_space`、`cannot_create_temp` |

---

*本文档与 `luma-sync` 实现、`docs/fixtures/protocol-v2/*.json` 黄金向量一一对应；如有歧义以本文档的精确字节串与黄金向量为准，并应同时修正文档、向量与实现。*
