# Luma 局域网同步协议 v1（规范）

本文档是 macOS 端与 Android 端同步实现的**规范性契约**。两端实现必须语义一致，一致性由 `docs/fixtures/sync/` 下的共享 fixtures 在两端单测中验证：`merge(local, remote) == merged`。

角色：**macOS 端为服务端**（常驻菜单栏进程），**Android 端为客户端**。无云端、无账号。

设备发现与寻址按 §1 的 DNS-SD 契约：`deviceId` 是稳定身份，`host:port` 只是可变的端点线索；发现只提供地址提示，配对密钥与鉴权仍是身份与信任的唯一依据。

---

## 1. 传输、发现与寻址

### 1.1 传输与端口

- 传输层：HTTP/1.1（服务端为 Network.framework 手写子集）。监听所有网卡，但在 accept 阶段只接受回环与私有地址（RFC1918 / 链路本地 / CGNAT / IPv6 ULA）。
- Mac 端口：优先绑定固定端口 **47821**；若该端口已被占用或启动失败，回退为由系统分配的临时高位端口（`NWListener` 使用 `.any`）。实际端口由 DNS-SD 的 SRV 记录发布，并写入配对二维码/手动文本。二维码和手动文本里的 `host:port` 只是**首次配对与最终回退用的初始地址**，不是设备身份（§1.3）；Mac 每次启动都重新尝试 47821，不记忆上次的临时端口。
- Android 传输端口：`TransferServer` 在应用进程存活且已配对时监听 `ServerSocket(0)` 分配的随机高位端口；同步信封继续携带 `transferPort`（兼容旧 Mac 与同步缓存回退，见 transfer-protocol §1），同时运行期间通过 DNS-SD 广播该端口（§1.2）。未配对或服务停止时不广播。
- 服务端**默认关闭**，用户在设置中开启；同步服务未运行时 Mac 不广播 `_luma._tcp`。

### 1.2 DNS-SD 发现契约

两端以 DNS-SD（macOS Bonjour / Android NSD）在 `local.` 域发布并浏览同一服务类型，统一写作 **`_luma._tcp`**（无尾点；DNS-SD 完整形式为 `_luma._tcp.`——Mac 的 `NetServiceBrowser` 浏览时使用带尾点的 `_luma._tcp.`，Android NSD 的 `discoverServices`/`registerService` 使用不带尾点的 `_luma._tcp`）。发现只用于**地址提示**，不能替代配对与鉴权。

**广播**

| 广播方 | 何时广播 | 实例名 | TXT |
| --- | --- | --- | --- |
| Mac（同步服务） | 局域网同步服务运行期间（设置开启后） | `Luma-<mac deviceId 前 8 位>` | `txtvers=1`、`v=1`、`proto=1`、`id=<mac deviceId>`、`role=mac` |
| Android（传输服务） | `TransferServer` 运行期间（已配对且进程存活） | `Luma-<myDeviceId 前 8 位>` | `txtvers=1`、`v=1`、`proto=1`、`id=<myDeviceId>`、`role=android` |

- 实例名：`Luma-` 加设备 `deviceId` 的前 8 个字符（UUID 小写，例如 `Luma-3f2a9c1b`）。实例名只用于展示与日志；mDNS 在重名时会自动追加 ` (2)` 等后缀，**不得用实例名匹配身份**。
- TXT 字段：

| 键 | 值 | 说明 |
| --- | --- | --- |
| `txtvers` | `1` | TXT 记录键值 schema 版本（RFC 6763 §6.7），只约束 TXT 内各键含义，**不等于**同步协议版本 |
| `v` | `1` | 旧版兼容字段，语义同 `proto`（旧版 Mac 只广播 `v=1`）；新广播同时带 `v=1` 与 `proto=1` |
| `proto` | `1` | Luma 应用/同步协议版本，对应 `/v1/*` 与同步信封 `protocol` |
| `id` | `<deviceId>` | 设备稳定身份（UUID 小写），与同步信封 `deviceId`、配对 `macDeviceId` 同值 |
| `role` | `mac` \| `android` | 广播方角色 |

- **端口在 SRV 记录中，不写入 TXT**；主机地址由 SRV 指向的 A/AAAA 记录给出，TXT 不包含 IP/host。
- **TXT 不含任何密钥、token、proof 或设备名**；配对密钥仍只经屏幕光学通道（二维码/手动文本）传递（§2）。TXT 是公开可读的局域网元数据，只放路由与匹配所需的最小信息。
- 三个版本号互相独立，不要混用：二维码/手动文本的 `v=1` 是**配对邀请 URI schema 版本**；同步信封的 `protocol=1` 是**同步协议版本**；TXT 的 `txtvers=1` 是 **TXT schema 版本**；`proto`（旧字段 `v`）才是 Luma 应用/同步协议版本。
- 解析方必须忽略不认识的 TXT 键与未知取值；匹配身份以 TXT `id` 为准、`role` 用于区分角色。**当前 v1 实现的身份匹配只校验 `id` 与 `role`**：`txtvers`/`v`/`proto` 仅用于广播、日志/诊断与未来版本门控，不参与匹配或拒绝。`id` 去掉首尾空白后大小写敏感精确比较（统一小写 UUID）；`role` 比较时归一为小写，空值视同缺省。
- 地址校验：解析出的地址必须通过局域网校验（RFC1918、链路本地、CGNAT、IPv6 ULA/链路本地）；公网地址一律丢弃。优先级（两端一致）：**IPv4 非链路本地 → IPv6 ULA → IPv4 链路本地**；Android 还把未带 scope 的链路本地 IPv6（`fe80::`）列为最后回退，Mac 直接跳过无法拨号的链路本地 IPv6；两端都跳过带 `%` 的 scoped IPv6 与回环地址（`::1`、`127.0.0.0/8` 不用于跨设备发现/连接）。没有可用地址时忽略该服务并回退到缓存/初始地址。

**发现方向与匹配**

- **Android 发现 Mac**：浏览 `_luma._tcp`，对每个解析出地址的实例校验 TXT：`id == 已配对 macDeviceId`，且 `role` 为 `mac`、空或缺省（兼容不写 `role` 的 Mac/容错大小写）。`role=android` 或 `id` 不匹配的服务一律忽略；旧版 Mac 只有 `v=1`、没有 `id`，因此无法匹配，自动走回退链。
- **Mac 发现 Android**：浏览 `_luma._tcp`，只接受 `id` 属于钥匙串已配对设备表且 `role` 为 `android` 或缺省（兼容旧端/容错大小写）的服务；未知 `id`、`role` 为其它值的服务丢弃，不写端点缓存。匹配到后把解析出的 `host:port` 写入传输端点缓存的 `discovery` 来源（transfer-protocol §1）。
- **身份与端点分离**：`deviceId` 是稳定身份，配对（key/token）绑定到 `deviceId`；`host:port` 是随时可能变化的端点线索。DHCP 换 IP、切网、重启或端口回退都不改变设备身份，也不要求重新配对（前提是发现或回退链能找到新地址）。
- 发现失败/超时不是致命错误：跳过发现端点，继续使用最近成功端点与配对初始地址（§1.4）。

### 1.3 端点来源、缓存与在线语义

- **Android 端（客户端）** 持久化两类地址（`PairedInfo`）：
  - `seedHost/seedPort`：配对二维码/手动文本里的初始地址，配对成功后写入，此后不变；
  - `host/port`：**最近成功端点**（last-known-good），仅在一次经过鉴权的请求成功后更新为实际连通的 `host:port`；网络失败、401、被拒、解密失败都不更新。
  - 旧版密文缺少 `seed` 字段时，加载时回退为 `seed = host/port`（§1.5）。
- **Mac 端（服务端）** 为每台已配对设备**分别保存**两份传输端点（分 key 持久化，条目带来源 `source`）：
  - `sync`（`luma.transfer.sync-endpoints.v1`）：处理 `/v1/sync` 时由连接对端 IP + 信封 `transferPort` 得到；
  - `discovery`（`luma.transfer.discovery-endpoints.v1`）：由 `NetServiceBrowser`/`NetService` 发现 `role=android`（或缺省）且 `id` 已配对的服务解析得到。
  - **主端点选择**：24 小时内刷新过的 `discovery` 优先；否则用 `sync`；只有过期的 `discovery` 时退回它（UI 显示离线）。另一来源（ip/port 不同）作为回退端点，用于发送 `announce` 阶段的网络错误回退（transfer-protocol §1）。
  - **服务移除/同步到达**：发现服务移除或解析失败只清 `discovery` 端点，`sync` 缓存保留并回退为主端点；收到有效同步信封时更新 `sync` 并清除该设备的 `discovery` 条目（同步是权威地址）。发送成功（finish 通过）后刷新实际使用端点的 `updatedAt`，来源保持不变。
  - **旧数据兼容**：旧 key `luma.transfer.endpoints.v1` 仍写成「当前最佳端点」（发现优先于同步）供旧版/降级读取；启动时优先读两份新 key，只有两份新 key 都不存在才迁移旧 key（无 `source` → `sync`，`source=discovery` → `discovery`）。
- **在线语义**：Mac 主端点以 `updatedAt` 计 24 小时 TTL，只用于 UI 的「在线 / 24 小时内未同步」提示（设置页「已配对设备」列表与文件传输目标列表共用该状态）；发现解析成功会刷新 `discovery` 端点时间，发送成功会刷新所用端点时间。TTL 不是发送的硬性门控：有端点就会尝试发送（主端点失败时 announce 阶段回退另一来源端点），失败在发送任务与传输记录中明确报错，不静默（transfer-protocol §1/§5）。

### 1.4 候选回退链与错误分类（Android 发起）

Android 在**配对、同步、传输**发起前都先解析候选端点，顺序固定：

1. **发现端点**：本次 NSD 发现 `_luma._tcp` 解析出的 Mac 地址（匹配 `id == macDeviceId`；最多取 2 个，按 IPv4 非链路本地优先排序）；
2. **最近成功端点**：`PairedInfo.host/port`；
3. **配对初始地址**：`PairedInfo.seedHost/seedPort`（旧密文回退为 `host/port`）。

规则：

- 逐项校验（见下条）后按规范化 `host:port` 去重（只保留最先出现者），非法项丢弃；发现端点最多 2 个、总数最多 **4** 个候选。
- **候选校验**：每个候选（包括发现、最近成功端点、seed）都要通过 `LanDiscovery.normalizeHost` + 端口 1–65535：拒绝回环（`127.0.0.0/8`、`::1`）、带 `%` 的 scoped IPv6、公网、非法主机名/端口；规范化后去重（去首尾空白/方括号、IPv6 小写、`::ffff:a.b.c.d` 归一为 IPv4）。因此 seed 为回环地址的邀请会被判为无候选（配对失败并提示检查配对文本），不会连回本机。
- **发现会话与缓存**：同步、传输、配对共享同一个 `LanEndpointResolver`，用互斥锁串行化——**同一时刻只开一个 NSD 发现会话**（旧系统 `resolveService` 只有单槽，并发会丢回调；也避免并发 `discoverServices`）。发现结果带 1 秒短缓存，合并紧随其后的重复发现（含空结果，避免连续等满 3 秒超时），1 秒后或换 Mac 时重新发现。单次发现是 3 秒**总预算**：匹配到 Mac 即提前返回（最多 2 个端点）；超时返回已发现部分（通常为空），跳过发现端点继续使用最近成功端点与初始地址。
- 逐候选尝试时，**只有网络层错误**（连接失败、超时、IO）才切换到下一个候选；401、其它非 2xx、解密失败、协议版本过高都属于鉴权/协议错误，**不换候选**。
- **401**：不换候选、不重试；Android **同步与传输路径**都清空配对信息（触发 `onPairingCleared`，停止 `TransferServer` 与 NSD 广告）；同步状态置为未配对，传输任务失败并提示重新配对。Mac 端撤销设备后 token 立即失效，表现相同。
- **仅鉴权成功后更新最近成功端点**：同步成功（响应解密、合并应用）后以实际连通的 `host:port` 调用 `updatePairedEndpoint`；配对成功（`/v1/pair` 返回 token）后 `seed = 邀请地址`、`host/port = 实际成功端点`；传输在 `announce` 回包 AEAD 验证通过后（无论 `accepted` 与否，均证明对端持有密钥且 token 有效）更新，`chunk`/`finish` 失败不更新。失败不写缓存。
- 配对时的候选链为「发现端点（按邀请中的 `macDeviceId` 匹配）→ 邀请中的初始地址」；403（key 错/过期/限速）与协议过高不重试、不换候选，返回失败原因（服务端拒绝）。
- 同步：同一时刻只允许一个 `syncOnce` 在跑；重叠触发会等待在途同步结束并按其最终状态返回，不重复请求（取消时状态回到 Idle）。候选回退在一次同步内完成；全部候选网络失败时返回可操作错误文案（无法连接 Mac（已尝试 N 个地址）：同一 Wi-Fi（非访客/AP 隔离）、Mac 已开启局域网同步、关闭 VPN、Android 模拟器不支持 mDNS、OEM 联网权限、macOS 本地网络访问），不静默。
- 传输（Android → Mac）：仅 `announce` 阶段允许因网络错误切换候选；`announce` 回包通过 AEAD 验证后固定端点，后续 `chunk`/`finish` 中途失败不换地址重试；401 不换候选并清配对（transfer-protocol §1）。
- Mac → Android 的寻址在 Mac 侧完成（新鲜的发现端点优先、同步缓存回退；announce 阶段网络错误可在主/回退端点间切换），见 transfer-protocol §1。

### 1.5 兼容性（旧客户端 / 旧数据）

| 场景 | 行为 |
| --- | --- |
| 旧 Android（不浏览 NSD、不广播、密文无 seed） | 仍可配对/同步/传输：Android 用已存 `host:port`；Mac 发现不到手机广播，使用同步缓存端点（`source=sync`，来自同步信封 `transferPort` + 连接源 IP），与旧版一致。若 Mac 的 IP 因 DHCP 变化或 47821 被占用而回退临时端口，旧 Android 无法自动跟随，需要重新配对（已知限制） |
| 旧 Mac（TXT 只有 `v=1`，无 `id`/`role`，未实现 47821 优先） | 新 Android 发现不到可匹配的服务，回退最近成功端点/配对初始地址；配对与同步协议本身不变，地址未变时仍可用 |
| 旧版 Android 配对密文（无 `seedHost/seedPort`） | 加载时 `seed = host/port`，行为与旧版一致；后续更新成功端点时按新格式写回并保留 seed |
| 旧版 Mac 端点缓存 JSON（单一 key `luma.transfer.endpoints.v1`，无 `source`） | 首次启动迁移到分来源 key：无 `source` → `sync`；`source=discovery` → `discovery`；旧 key 继续被镜像为当前最佳端点，供降级读取 |
| 旧 Mac ↔ 新 Android 传输 | 新 Android 仍走候选链（发现无结果 → 最近成功端点 → 初始地址）；Mac 仍接收 `/v1/transfer/*` |
| 新 Mac ↔ 旧 Android 传输 | 走同步缓存（旧 Android 的 `transferPort` + 连接源 IP），不依赖 `_luma._tcp` 广播 |

## 2. 配对（密钥不经网络传输）

配对密钥通过**屏幕光学通道**（二维码）传递，明文网络中不出现任何密钥。设备身份以 `deviceId` 为准；配对二维码/手动文本里的 `host:port` 只是初始回退地址（§1.3）。

1. Mac 设置页展示二维码，内容：

   ```
   luma://pair?v=1&host=192.168.1.5&port=47821&key=<base64url 32字节随机密钥>&mac=<mac端deviceId>
   ```

   `key` 每次生成新的；配对会话 10 分钟过期（`expiresAt = createdAt + 600s`），每分钟最多接受 5 次失败尝试。同屏提供可复制的文本形式（无相机场景手动粘贴），**实际为三行**：

   ```
   192.168.1.5:47821
   <base64url 32字节密钥>
   mac=<mac端deviceId>
   ```

   第三行 `mac=` 不是冗余：Android 端要靠 `macDeviceId` 派生 AEAD 密钥（§3）；只有两行（地址 + key）的旧文本无法完成配对。Android 也接受整段 `luma://pair?...` 链接。`host` 取 Mac 当前活动局域网 IPv4（优先物理接口/私网地址），`port` 为实际监听端口（47821 优先，占用时回退临时端口）。
2. Android 发起 `POST /v1/pair`，请求体（明文 JSON）：

   ```json
   {
     "deviceId": "android端UUID",
     "deviceName": "Pixel 8",
     "platform": "android",
     "proof": "<base64: HMAC-SHA256(key, deviceId + \"\\n\" + deviceName + \"\\n\" + platform)>"
   }
   ```

   `proof` 向 Mac 证明 Android 持有二维码中的 key，而 key 本身不出现在网络上。配对前 Android 先按邀请中的 `macDeviceId` 做一次 NSD 发现，候选链为「发现端点 → 邀请地址」，仅网络错误换候选；403（key 错/过期/限速）与协议过高不重试、不换候选（返回服务端拒绝，UI 展示失败原因）。配对失败不会改动既有配对信息。
3. Mac 校验 proof（与当前展示的 key 比对，key 生成后 10 分钟过期，每分钟最多接受 5 次尝试）。通过后：

   ```json
   { "token": "<base64url 24字节随机token>", "deviceName": "MacBook Pro", "protocol": 1 }
   ```

   Mac 在钥匙串（`app.luma.launcher.sync` / `devices`）记录 `{deviceId, deviceName, platform, token, key, grantedAt}`。Android 在 Keystore 加密文件中记录 `{seedHost, seedPort, host, port, macDeviceId, key, token, myDeviceId, deviceName}`：`seed` 为邀请中的初始地址，`host/port` 为本次实际成功的端点（旧版密文只有 `host/port`，加载时回退为 `seed = host/port`）。之后地址变化只需更新最近成功端点，不必重新配对。
4. 之后所有请求携带 `Authorization: Luma <base64url token>`；撤销 = Mac 删除该设备条目，token 立即失效（401）。Mac 的发现逻辑不再接受被撤销 `deviceId` 的服务，端点缓存也不再为它更新；Android 在下一次同步/传输收到 401 时清空配对信息、停止 `TransferServer` 与 NSD 广告，并提示重新配对。

## 3. 加密信封

`POST /v1/sync` 的请求与响应体均为明文 JSON：

```json
{ "nonce": "<base64 12字节>", "ciphertext": "<base64 AES-256-GCM密文+16字节tag>" }
```

- 明文 = 同步信封（第 4 节）的 UTF-8 JSON。
- 加密密钥：`AEAD = HKDF-SHA256(ikm=配对key, salt="luma-sync-v1" + macDeviceId + androidDeviceId, info="luma-aead-v1", L=32)`。两端设备 id 均已知，可各自独立派生。
- AAD = 请求路径字节串 `/v1/sync`。
- nonce 每次请求/响应随机生成，不得重用。
- 发现（DNS-SD）只提供 `deviceId` 与地址提示，不携带任何密钥或证明；配对密钥不因发现机制而进入网络。

## 4. 同步信封

`POST /v1/sync`：请求体解密后为**发起方全量状态**；服务端执行 merge（第 6 节），把合并结果应用到本地存储，并以**合并后的全量状态**作为响应。客户端收到后对 `merge(本地, 响应)` 再做一次幂等合并并应用。两次合并由幂等性保证收敛到同一结果。

```jsonc
{
  "protocol": 1,
  "deviceId": "本端UUID",
  "deviceName": "Pixel 8",
  "platform": "android" | "macos",
  "appVersion": "1.0",
  "syncedAt": 1765432100.5,
  "datasets": {
    "<datasetKey>": {
      "records": [
        {
          "id": "记录id（字符串）",
          "deviceId": "最后修改此记录的设备UUID",
          "updatedAt": 1765432100.5,       // epoch秒，Double，毫秒精度
          "deletedAt": null,               // 墓碑时间戳，null=存活
          "payload": { }                    // 见数据集表；墓碑记录 payload 为空对象 {}
        }
      ]
    }
  }
}
```

字段规范：

- 所有时间戳为 **epoch 秒、Double**、毫秒精度（Mac 端负责与 reference-date 互转）。
- 不认识的顶层字段、不认识的 datasetKey、记录内不认识的 payload 字段一律**保留忽略**（前向兼容）。
- `datasets` 中**缺失的 datasetKey 表示「本端对该数据集无话可说」**：合并时保留另一端的原样记录，不做任何删除推断。墓碑（`deletedAt != null`）才是显式删除。
- Android 端可选携带顶层字段 `transferPort`（整数；服务未监听时省略）：Mac 在同步时据此记录该设备的传输端点（`source=sync`），同时保留给不认识 DNS-SD 的旧客户端做回退；缺失即忽略（transfer-protocol §1）。信封头部字段不参与合并比较（§6）。

## 5. 数据集

| datasetKey | 记录 id | payload 字段 |
| --- | --- | --- |
| `calendar.events` | 事件 UUID | `{title: String, date: Double(epoch秒), reminderLead: Int?（分钟，0=准时）, recurrence: "daily"\|"weekly"\|"monthly"\|"yearly"?（可选，缺省=不重复）, createdAt: Double}` |
| `weather.locations` | Open-Meteo geocoding id 的十进制字符串 | `{name, admin1, country: String, latitude, longitude: Double, timezone: String}` |
| `weather.dataSource` | `"default"` | `{value: "automatic"\|"openMeteo"\|"metNorway"\|"chinaMeteorologicalAdministration"\|"nationalMeteorologicalCenter"}` |
| `stocks.watchlist` | canonical 代码（如 `0700.HK`） | `{providerCode, name, marketName, currency: String}` |
| `stocks.colorTheme` | `"default"` | `{value: "greenUpRedDown"\|"redUpGreenDown"}` |
| `stocks.dataSource` | `"default"` | `{value: "automatic"\|"tencent"\|"eastMoney"\|"sina"}` |
| `twofactor.accounts` | 账户 UUID | `{issuer, name: String, algorithm: "sha1"\|"sha256"\|"sha512", digits: Int, period: Int, createdAt: Double}` |
| `twofactor.secrets`（可选） | 账户 UUID | `{secret: String（Base32，已归一化大写）}` |

规则：

- 快照类数据（天气实况、股票行情、缓存字段）**不同步**；地点/自选的元数据是权威数据，各端拿到后自行拉取行情。
- `twofactor.secrets`：本端设置里「同步两步验证密钥」开关打开时才**发送**；接收端同样只有本地开关打开才**应用**（开关关闭时静默忽略，不删除本地密钥）。开关状态本身不同步。
- 删除一个 2FA 账户时，若密钥同步开启，**两个 datasetKey 都要产生墓碑**。
- 记录首次进入同步体系（尚无元数据）时：`updatedAt` 取 payload 的 `createdAt`（有此字段者），否则取首次观测时刻，`deviceId` 取当前设备。
- 数据集按客户端实现能力可选：未实现的 `datasetKey` 不上报；对端按 §4 的缺失数据集规则透传。Android 客户端自 1.2.0 起不包含天气模块，不上报/不应用 `weather.*`。
- 应用合并结果时，已有记录必须采用 winner 的 payload：`calendar.events`/`twofactor.accounts` 可整体替换；`weather.locations`/`stocks.watchlist` 只替换同步字段，保留本地行情/快照缓存。不要只增删而不更新，否则会用 winner 的新时间戳反复发送旧 payload。
- `calendar.events.recurrence`（可选，前向兼容）：缺省或未知取值表示**不重复**（按一次性事件处理，不丢弃整条记录）；已知取值为 `daily`（每天）、`weekly`（每 7 天同一星期）、`monthly`（每月同一日；当月没有该日则跳过，如 1/31 → 2 月不补、3/31 再发生）、`yearly`（每年同月同日；2/29 仅在闰年出现）。`date` 是首次发生时刻，重复发生沿用其本地时/分并只向 `date` 当天及之后展开，不设结束日期；不存在单独的 occurrence 记录，标题/提醒/重复规则都属于同一事件（客户端按系列编辑/删除）。未实现该字段的旧端应忽略它并按不重复显示；写入端缺省时不写该字段（`encodeIfPresent` 语义），回传时保留已知取值。

## 6. 合并算法（规范性）

```
merge(local, remote) -> merged:
  merged.datasets = {}
  for key in (local.datasets.keys ∪ remote.datasets.keys):        # 顺序无关
    if key ∉ local.datasets:   merged.datasets[key] = remote.datasets[key]   # 原样透传
    elif key ∉ remote.datasets: merged.datasets[key] = local.datasets[key]    # 原样透传
    else:
      records = {}
      for id in (local[key].ids ∪ remote[key].ids):
        l = local[key][id]; r = remote[key][id]
        records[id] = (l==nil) ? r : (r==nil) ? l : winner(l, r)
      merged.datasets[key].records = 排序(records.values, by id 字典序)
  return merged

winner(l, r):                                  # 完全确定，与输入顺序无关
  1. updatedAt 大者胜
  2. updatedAt 相等 → deviceId 字典序大者胜
  3. 再相等（同一设备同一毫秒双写，实际不可达）→ payload 的规范 JSON 字典序大者胜：
     规范形 = 紧凑 JSON、对象键按码点排序、无空白；墓碑视为 payload={}（只比较 payload，不比较记录头）
```

性质：

- 幂等：`merge(A, merge(A, B)) == merge(A, B)`。
- 「复活」不需要特判：删除后再添加，新记录 `updatedAt` 更大，自然胜过墓碑。
- 墓碑保留：合并后丢弃 `updatedAt < 本端now - 30天` 的墓碑（两端各自清理，轻微偏移无害：被对端墓碑覆盖的一端最多多保留 30 天）。
- 时钟偏差：LWW 按 `updatedAt` 数值比较，不承诺因果正确。两端时钟需大致准确。

## 7. 同步时机

- Android：进入前台时自动同步一次；同步设置页手动按钮；可选「前台期间每 5 分钟」。配对、同步、传输发起前都会先做一次 NSD 发现（单次 3 秒超时；共享 resolver 同一时刻只开一个会话，1 秒短缓存合并重复发现），发现失败不阻断回退（§1.4）。
- Mac：不主动连接手机（无推送、无常驻连接）；本地数据变更只置 dirty 标记，等 Android 下一次来取。Mac 应用启动时即开始 Bonjour 浏览（发现 Android 传输服务，刷新发送端点），退出时停止；同步服务开启时广播 `role=mac`。浏览本身不建立设备连接。
- 数据量：单端全量 < 100 KB，全量快照同步不需要断点续传。

## 8. 错误与前向兼容

| 场景 | 行为 |
| --- | --- |
| 网络错误（连接失败/超时/IO） | Android 按候选链（发现 → 最近成功 → 初始地址）切换下一个候选；全部失败给出可操作提示（无法连接 Mac（已尝试 N 个地址）：同一 Wi-Fi（非访客/AP 隔离）、Mac 已开启局域网同步、关闭 VPN、Android 模拟器不支持 mDNS、OEM 联网权限、macOS 本地网络访问），不更新最近成功端点。Mac → Android 发送在 `announce` 阶段对网络错误回退另一来源端点；全部失败在发送任务与传输记录中标错。其余排障提示见 README「已知限制」 |
| token 无效/被撤销（401） | 不换候选、不重试；Android **同步与传输路径**都清空配对信息、停止 `TransferServer` 与 NSD 广告；同步状态置为未配对，传输任务失败并提示重新配对 |
| 配对被拒（403：key 错/过期/限速） | 不重试、不换候选；返回服务端拒绝，UI 展示失败原因 |
| `protocol` 大于本端支持 | 提示升级，不盲同步，不换候选 |
| 解密失败 | 400，双方不改变任何本地状态，不换候选 |
| 接收端拒绝（如接收开关关闭、磁盘不足） | 不重试、不换地址；发送端展示拒绝原因 |
| merge 期间本地变更 | 无锁：快照在读取瞬间取值，下一次同步收敛 |

## 9. 一致性测试（共享 fixtures）

`docs/fixtures/sync/*.json`，每件格式：

```jsonc
{ "name": "…", "local": <envelope>, "remote": <envelope>, "merged": <envelope> }
```

两端单测各读取全部 fixtures，断言 `merge(local, remote)` 与 `merged` **语义相等**（解析为各自信封模型后按 datasetKey→id 对齐比较，忽略 JSON 键序与空白）。fixtures 覆盖：双向首次同步、LWW 冲突、墓碑、复活、deviceId 平局、缺失 dataset 透传、单例数据集、时钟回拨、空对空。

新增 fixture 必须两端同步更新。

发现/寻址不涉及合并语义，不进入共享 fixtures；DNS-SD 字段、TXT 解析、地址选择、候选排序/去重/上限、旧数据兼容与回退分类由两端各自单测覆盖，真实局域网端到端验证记录见 transfer-protocol §6 与 `android/ARCHITECTURE.md` §3.8。
