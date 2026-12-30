# Luma Android 客户端设计方案

> **状态（2026-12-14）**：方案已确认并已落地。同步协议规范定稿于 [sync-protocol.md](sync-protocol.md)（含 11 个共享合并 fixtures，Swift/Kotlin 双端单测共用）；文件传输协议见 [transfer-protocol.md](transfer-protocol.md)。Mac 端同步/传输层、Android 客户端四个模块（日历/股票/两步验证/传输）与设置页均已实现。2026-12 增补**发现式寻址**：两端以 DNS-SD（`_luma._tcp`）发现彼此，Mac 优先固定端口 47821，Android 按「发现端点 → 最近成功端点 → 配对初始地址」回退，解决 DHCP 换 IP / 端口变化导致的失联；配对密钥仍只经二维码/手动文本传递。决策记录：仓库内 `android/` 目录、全部数据双向同步、不做过渡导入、中英双语。

目标：一个轻量的原生 Android 端，与 macOS 版通过局域网双向同步数据，并复用同一条配对/加密通道互传文件；移植日历、股票、两步验证三个插件，外加文件传输。

---

## 1. 现状盘点（决定方案的硬事实）

| 数据 | Mac 端现状 | 同步涉及内容 |
| --- | --- | --- |
| 日历事件 | `[LumaCalendarEvent]`（UUID/title/date/reminderLead/createdAt）存 UserDefaults `luma.calendar.events.v1` | 事件全量，双向增删改 |
| 农历/节气/节假日 | `LumaCalendarData` 纯本地计算：农历走内置 1900–2100 年表（与 Mac `Calendar(.chinese)` 逐日一致），节气是 2000–2099 系数表 + 少量 pinned 修正，节假日 2025/2026 内置表 | 不需要同步，直接移植算法与表 |
| 股票 | 自选记录 `[StockSnapshot]` 存 `luma.stock.query-records.v1`；红涨绿跌 `luma.stock.color-theme.v1`；数据源 `luma.stock.data-source.v1`；行情走公网 API（eastmoney / 腾讯 / 新浪） | 同步自选列表与偏好；行情两端各自拉公网 |
| 两步验证 | 账户 `[TwoFactorAccount]` 存 `luma.twofactor.accounts.v1`；**密钥在钥匙串单条目**（`app.luma.launcher.two-factor`，JSON `{uuid: secret}`），配置导出从不包含密钥 | 账户元数据常规同步；密钥需显式开关、加密同步 |
| 插件设置 | `Luma.pluginConfigurations` 等 | Android 端交互形态不同，不逐项同步，只同步上面列出的语义化数据集 |

关键结论：

1. 需要同步的三类数据量都很小（事件/自选/账户各 < 1000 条），同步可以走「全量快照 + 每条 LWW 合并」，不需要增量游标协议。
2. 股票的**行情数据**是公网免密钥 API，Android 直连即可，不经过 Mac 代理；需要同步的只有**配置**（自选、数据源偏好）。天气模块已从 Android 端移除，Mac 端天气数据不参与 Android 同步。
3. Mac 端存储格式不需要改动：同步引擎作为现有 store 的观察者，在旁边记录 `updatedAt/deletedAt` 元数据即可。
4. Mac 端 README 明言「不依赖任何第三方软件包」，新增的 LAN 同步服务也应零依赖（Network.framework + CryptoKit 手写 HTTP/1.1 子集）。

## 2. 总体架构

```
┌─────────────────────── macOS (Luma) ───────────────────────┐
│ 现有 store（UserDefaults / Keychain，格式不变）            │
│        ▲ 观察/diff                    ▲ 读写               │
│ SyncEngine（新增）── 生成/合并数据集 ── SyncServer（新增） │
│                                  NWListener, HTTP          │
│                                  Bonjour 广播 role=mac     │
│                                  NetServiceBrowser 发现手机 │
└────────────────────────┬───────────────────────────────────┘
                    局域网  AES-256-GCM 加密的 JSON
                         │ 配对：Mac 出二维码，Android 扫
┌────────────────────────┴───────────────────────────────────┐
│ Android（新增 android/ 工程）                              │
│ SyncClient ── MergeEngine（与 Mac 端语义一致的 LWW）       │
│ LanDiscovery：NsdManager 发现 Mac / 广播 / 候选端点        │
│ 本地 FileStore（JSON 文件，字段与 Mac 端兼容）             │
│ 2FA 密钥 → Android Keystore 加密文件                       │
│ 股票 → 直连公网 API；日历 → 移植的本地算法                 │
└────────────────────────────────────────────────────────────┘
```

- **Mac 是常驻进程**（菜单栏应用），适合做服务端；Android 做省电的客户端，只在需要时连接。
- 无云、无账号、无公网暴露面。

## 3. Android 端设计

### 3.1 技术栈（轻量优先）

| 项 | 选择 | 理由 |
| --- | --- | --- |
| 语言/UI | Kotlin + Jetpack Compose + Material 3 | 与 Mac 端「原生、无 WebView」哲学一致；开发效率高 |
| 网络 | OkHttp | 一个小依赖，股票多数据源需要顺手的 HTTP 客户端 |
| 序列化 | kotlinx.serialization | 与 Mac 端 JSON 字段一一对应，便于互通 |
| 本地存储 | 单 JSON 文件/数据集（filesDir，原子写） | 数据量小，镜像 Mac 的 UserDefaults+JSON 模式；不引 Room/DataStore |
| 二维码 | 扫码：CameraX + zxing-core；生成：zxing | zxing-core 纯 Java 约 0.6 MB；不引 ML Kit |
| minSdk | 26（Android 8.0） | 覆盖 >97% 设备；农历改用内置 1900–2100 年表（与 Mac 的 `Calendar(.chinese)` 逐日一致），不依赖系统 ICU 版本差异 |
| 依赖注入 | 无框架，Application 手工装配 | 避开 Hilt/KSP 的构建开销 |
| 后台 | 仅日历提醒用 AlarmManager + BroadcastReceiver | 无前台常驻服务，不做常驻同步，省电 |
| 语言 | 中/英双语，跟随系统（对齐 Mac 的 L10n 机制） | strings 资源 zh / en |

体积预算（R8 压缩后 release APK）：**约 5–7 MB**（Compose 是大头；不含相机扫码约 4 MB）。

### 3.2 模块结构

单 `:app` 模块（体量小，多模块只增加构建复杂度），按包组织：

```
android/
├── settings.gradle.kts / build.gradle.kts / gradle/
└── app/src/main/java/app/luma/android/
    ├── LumaApp.kt / MainActivity.kt
    ├── core/        # 主题、L10n、JSON、FileStore、KeystoreCrypto
    ├── sync/        # 配对、SyncClient、MergeEngine、SyncCoordinator、SyncSettingsStore、
    │                # LanDiscovery（纯规则 + 候选解析）、NsdMacEndpointDiscovery（NSD 发现）、
    │                # LanServiceAdvertiser（NSD 广告）
    ├── feature/
    │   ├── calendar/   # 农历算法移植、EventStore、AlarmScheduler、月视图 UI
    │   ├── stocks/     # StockService 移植、自选管理、Canvas 走势图
    │   ├── twofactor/  # TOTP、AccountStore、密钥箱、扫码导入
    │   └── transfer/   # 传输收发、会话状态机、记录与通知
    └── settings/    # 同步设置、偏好、配对扫码
```

本地文件（filesDir/luma/）：`events.json`、`stock-watchlist.json`、`twofactor-accounts.json`、`sync-meta.json`；2FA 密钥单独一个 AES-GCM 加密文件，密钥存 Android Keystore；收到的文件在 `filesDir/received/`。

### 3.3 界面范围（对应 Mac 功能的手机形态）

- **导航**：单 Activity + 底部悬浮胶囊导航四页（日历 / 股票 / 两步验证 / 传输）+ 设置整页；二级页（股票详情、两步验证编辑/扫码、日历事件编辑）隐藏大标题与底部导航，改为自带返回圆钮的全屏页；页面切换有滑动/淡入淡出过渡，深色模式跟随系统。
- **日历**：月历网格（农历/节气/节假日角标，周末与节假日着色）→ 日详情与事件列表 → 添加/编辑事件（提醒提前量与 Mac 相同六档）→ 到点系统通知。
- **股票**：自选列表（价格/涨跌额/涨跌幅，红涨绿跌可切换）→ 详情（多周期走势，Compose Canvas 绘制）→ 添加（搜索，eastmoney suggest 接口）。
- **两步验证**：账户列表（验证码 + 倒计时环，临期标红、可隐藏数字）→ 添加（扫码 / 粘贴 otpauth://）→ 点击复制。
- **设置**：数据源偏好、语言、红涨绿跌、**局域网同步**（见下）。

### 3.4 视觉规范（ColorOS / OPPO 文件管理风格 · 紧凑版）

Android 端 UI 在 2026-12 统一为 **ColorOS 系统文件管理风格**，并在第二版做了一次紧凑化：中性灰底 + 纯白圆角卡片 + 高饱和圆角图标块；四页共用同一套骨架——**紧凑标题头 → 单张摘要卡 → 分区标题 → 分组列表卡**，把首屏留给内容本身。所有 token 与组件集中在 `core/ui/`，功能模块只能消费，不得自建卡片/标题/配色（与 ARCHITECTURE.md 的骨架层约束一致）。

**色彩**（`LumaTheme.kt`）

| 语义 | 浅色 | 深色 |
| --- | --- | --- |
| 页面底色 | `#F2F3F5` 中性灰 | `#000000` 纯黑 |
| 卡片 | `#FFFFFF` | `#1A1A1E` |
| 主文字 / 次文字 | `#0C0C0F` / `#8A8A90` | `#F3F3F5` / `#9A9AA1` |
| 分割线 | `#EDEEF1` | `#2C2C31` |
| 主色（开关、选中、进度） | `#1F6BFF` | `#6C9BFF` |
| 分类色块 | 蓝 / 紫 / 橙 / 绿 / 青 / 粉 / 棕 高饱和 | 同色相 |

卡片**不描边、不投影**，层级只靠底色与留白；页面不使用渐变或光晕。图标块为 40dp、圆角约 13dp、白色图标；行内分割线从文字左缘（66dp）内缩。

**排版与间距（紧凑档）**

- 页面标题 30sp ExtraBold（`headlineMedium`），副标题 11.5sp 灰色，两者紧贴；
- 摘要大数字 30sp ExtraBold（`displaySmall`），单位/说明 11.5–12sp 灰色；
- 列表行标题 15.5sp Medium、说明 11.5sp；分区标题 14sp SemiBold；
- 页面左右留白 16dp，卡片内边距 14–16dp，卡片间距 10dp，卡片圆角 22dp；
- 列表行上下内边距 9dp、图标 40dp；搜索胶囊高约 40dp；底部悬浮导航图标 22dp、文字 10.5sp。

**组件**（`core/ui/LumaComponents.kt`）

| 组件 | 用途 |
| --- | --- |
| `LumaPageHeader` / `LumaTopAction` | 紧凑大标题 + 右侧 40dp 圆形操作钮（白底黑图标） |
| `LumaCard` / `LumaGroupCard` / `LumaListRow` | 白卡容器与分组列表行（图标/标题/说明/尾巴/箭头/内缩分割线） |
| `LumaIconTile` / `LumaLetterTile` | 40dp 高饱和圆角图标块、字母块 |
| `LumaSectionHeader` / `LumaAddButton` | 分区标题（标题 + 可选计数 + 右侧操作）；统一 32dp 蓝色圆形添加钮 |
| `LumaStatCard` / `LumaProgressBar` | 大数字卡与圆头进度条（当前页面主要用自排摘要卡） |
| `LumaSearchField` / `LumaTextField` | 胶囊搜索条、灰底无边框表单输入 |
| `LumaPill` / `LumaEmptyState` | 胶囊标签、空状态 |
| `LumaBottomBar` | 悬浮胶囊导航：白底、无描边、选中纯黑、未选中浅灰 |

**页面骨架**

- 主页面统一骨架：标题头（右侧设置圆钮）→ **单张摘要卡** → 分区标题（摘要卡已展示的数字不在标题重复）→ 白色分组卡列表 → 可选脚注。摘要卡是每页唯一的大数字区域，不再并排两张高卡。
- 二级页：返回圆钮 + 页面标题/保存按钮，隐藏大标题与底部导航；表单放在白卡里、输入框为灰底胶囊。
- 日历：月卡（无底色日期格 48dp、选中黑/白圆、今天蓝环、事件蓝点、节气/节日角标、紧凑图例）→ 当日摘要卡（大日期 + 星期/月份 + 农历/节日 + 今天或节日标签）→ 「事件提醒 N 个」+ 添加钮 → 事件分组卡；事件编辑为全屏页（标题、时间拨盘、提醒下拉）。
- 股票：搜索胶囊 + 圆形刷新/偏好钮 → 摘要卡（自选数 + 涨/跌家数 + 刷新时间与配色约定）→ 「自选行情」→ 分组行情行（字母色块、价格、涨跌胶囊）→ 详情页（价格主卡、走势卡、三列指标卡；未取到行情时统一显示 `—`）。
- 两步验证：摘要卡（账户数 + 提示 + 隐藏/显示胶囊 + 添加钮）→ 「账户列表」→ 分组账户行（字母色块、21sp 等宽验证码、倒计时环、隐藏时缩小字号）。
- 传输：单张状态卡（左侧接收开关与状态，右侧配对设备，中间 1dp 竖线）→ 发送卡（选择文件行 + 文本输入）→ 「传输记录 N」→ 记录分组卡。
- 设置：返回圆钮 + 紧凑大标题 → 连接状态卡（配对/同步/开关）→ 同步与安全卡 → 版本卡；开关行标题左、开关右。
- 空状态：有操作按钮的用居中 `LumaEmptyState`，无操作的用紧凑单行卡。
- 按压反馈：所有可点区域的水波纹都按自身形状裁切，不出现直角高亮——底部导航与胶囊用胶囊圆角，整卡可点用卡片圆角（`LumaCard(onClick=…)`），列表行用内缩 16dp 的圆角高亮，图标按钮用圆形裁切；下拉选择框同样按圆角裁切。

## 4. 局域网同步协议

### 4.1 服务发现、寻址与配对

发现与寻址的规范契约见 [sync-protocol.md](sync-protocol.md) §1（DNS-SD 字段、匹配规则、候选回退链、错误分类与旧客户端兼容）；本节说明 Android 端落地方式。

1. Mac 设置页新增「局域网同步」：开关（**默认关闭**）、配对二维码、已配对设备列表（可撤销，并显示在线/离线状态，语义同传输端点 24h TTL）。
2. 开启后：`NWListener` 优先绑定固定端口 **47821**，被占用或启动失败时回退系统分配的临时高位端口；监听期间通过 Bonjour 广播 `_luma._tcp`。广播契约（两端共用）：
   - 实例名 `Luma-<mac deviceId 前 8 位>`（仅用于展示/日志，不作为身份）；
   - TXT：`txtvers=1`（TXT schema 版本）、`v=1`（旧版兼容字段）、`proto=1`（Luma 同步协议版本，对应 `/v1/*`）、`id=<mac deviceId>`、`role=mac`；
   - 端口由 SRV 携带，不写入 TXT；host 由地址记录解析，不在 TXT；TXT 不含 key/token/proof/设备名。
3. Android 端用 `NsdManager` 浏览 `_luma._tcp` 发现 Mac（`sync/NsdMacEndpointDiscovery.kt`）：
   - API 34+：`discoverServices` 发现服务，对 `onServiceFound` 得到的 `NsdServiceInfo` 调 `registerServiceInfoCallback(NsdServiceInfo, Executor, ServiceInfoCallback)` 获取解析结果（compileSdk 36 没有 `DiscoveryRequest` 重载，不要使用）。**回调 Executor 用 `appContext.mainExecutor`（常驻、不会终止）**：NsdManager 在超时/注销后仍可能向该 Executor 投递迟到回调，若用 `finally` 里 shutdown 的私有线程池，会在平台 ConnectivityThread 上抛 `RejectedExecutionException` 导致进程崩溃（Android 17 真机复现并已修复）；回调异常统一兜底只记日志；
   - API 26–33：`discoverServices` + 串行 `resolveService` 队列（`resolveService` 单槽，不能并发）；仅旧系统在解析期间短暂持有 `MulticastLock`（`CHANGE_WIFI_MULTICAST_STATE`），新系统不持；
   - 单次发现是 3 秒总预算：匹配到 Mac 即提前返回（最多 2 个端点）；超时返回已发现部分/空。结束时 `stopServiceDiscovery`、反注册回调、关闭 executor；用会话关闭标记忽略超时后的迟到回调；日志 tag `LumaSync`；
   - 匹配规则：TXT `id == 已配对 macDeviceId`，且 `role` 为 `mac`、空或缺省（大小写容错）；`role=android` 或 `id` 不匹配的服务忽略；无 `id` 的旧 Mac 不参与自动匹配（回退缓存/初始地址）；地址必须通过 `Pairing.isLocalHost` 局域网校验，优先非链路本地 IPv4，跳过带 `%` 的 scoped IPv6 与回环；
   - 发现失败/超时不是致命错误，跳过发现端点继续回退链。
4. Android 在**配对、同步、传输**前解析候选端点（`sync/LanDiscovery.kt` 的 `LanEndpointResolver`），顺序固定：**发现端点（≤2）→ 最近成功端点（`PairedInfo.host/port`）→ 配对初始地址（`seedHost/seedPort`）**；每个候选经 `normalizeHost` 校验并规范化（拒绝回环 `127/8`·`::1`、带 `%` 的 scoped IPv6、公网；IPv6 小写/去方括号/IPv4-mapped 归一），再按 `host:port` 去重，总数最多 4 个；seed 为回环的邀请会判无候选。**同步/传输/配对共享同一个 resolver，用互斥锁串行化——同一时刻只开一个 NSD 发现会话**（旧系统 `resolveService` 单槽；并发会丢回调）；发现结果带 1 秒短缓存合并重复发现（含空结果），1 秒后或换 Mac 重新发现。仅网络层错误换候选；**同步与传输路径的 401 都清配对、不换地址**（经 `onPairingCleared` 停止 `TransferServer` 与广播）；其它非 2xx、解密失败、协议过高不换候选；只在鉴权成功后更新最近成功端点（`updatePairedEndpoint`）：同步成功、配对成功、传输 `announce` 回包 AEAD 验证通过（无论接受与否），`chunk`/`finish` 失败不更新。配对成功时 `seed = 邀请地址`、`host/port = 实际成功端点`；配对时发现失败/超时（3 秒）不阻断，回退到邀请地址。全部候选网络失败时给出可操作文案（同 Wi-Fi（非访客/AP 隔离）、Mac 已开启局域网同步、关闭 VPN、模拟器不支持 mDNS、OEM 联网权限、macOS 本地网络访问）。
5. 配对二维码内容：`luma://pair?v=1&host=<ip>&port=<port>&key=<base64url 32字节密钥>&mac=<mac端deviceId>`（`v=1` 是配对邀请 URI schema 版本，与同步 `protocol`、TXT `txtvers` 互相独立）；密钥 10 分钟过期（`expiresAt = createdAt + 600s`），同一会话每分钟最多 5 次尝试。同屏提供可复制的三行文本：

   ```
   <ip>:<port>
   <base64url key>
   mac=<mac端deviceId>
   ```

   `mac=` 行是必需的：Android 用它作为 `macDeviceId` 派生 AEAD 密钥（只有地址 + key 的旧两行文本无法完成配对）；也接受整段 `luma://` 链接，以及第三行为 36 位 UUID 的兼容写法。二维码/文本中的 `host:port` 只是**配对初始回退地址**，不是设备身份；DHCP 换 IP 或端口变化不需要重新配对（前提是发现或回退链能找到新地址）。
6. Android「设置 → 局域网同步 → 连接 Mac」：扫码（或手动粘贴兜底）→ 先按邀请里的 `macDeviceId` 做 NSD 发现，候选链为「发现端点 → 邀请地址」，仅网络错误换候选；随后 `POST /v1/pair`，请求体携带 `deviceId/deviceName/platform` 与 HMAC-SHA256 proof；key 本身不出现在网络上。Mac 校验通过后返回 24 字节 token（不是共享密钥）；403（key 错/过期/限速）不重试、不换候选，返回服务端拒绝（UI 展示失败原因）。
7. 之后双方各自保存：Mac 存钥匙串 `app.luma.launcher.sync` / `devices`；Android 存 Keystore 加密文件 `sync-pairing.bin`，字段 `{seedHost, seedPort, host, port, macDeviceId, key, token, myDeviceId, deviceName}`（`host/port` 为最近成功端点，`seed` 为配对初始地址；旧密文缺 seed 或 seed 非法时回退 `seed = host/port`）。撤销 = Mac 删除条目，token 立即失效（401）；Android 在同步或传输收到 401 时都清空配对、停止 `TransferServer` 与广播、提示重新配对。
8. **Mac 发现 Android**：应用启动即用 `NetServiceBrowser`/`NetService` 浏览 `_luma._tcp`，只接受 `id` 属于已配对设备表且 `role` 为 `android`（缺省兼容）的服务，解析 IP + SRV 端口后写入 `discovery` 端点；**两份端点并存**（`discovery` 与 `sync` 分别持久化），24h 内刷新过的发现端点优先，否则用同步缓存；发现服务移除/失败时只清 `discovery`，同步缓存保留并回退为主端点；发送 `announce` 时网络错误可在主/回退端点间切换，`chunk`/`finish` 固定端点；同步到达时更新 `sync` 并清除该设备的 `discovery` 条目（同步是权威地址）；发送成功刷新实际使用端点时间；旧 key 继续镜像当前最佳端点以兼容降级。同步时的 `transferPort` + 连接源 IP 继续记录为 `sync`（兼容旧 Android）；24h TTL 只用于 UI 在线提示。退出应用时停止浏览。详见 [transfer-protocol.md](transfer-protocol.md) §1。

### 4.2 传输与加密

- HTTP/1.1 子集（Mac 端手写解析：请求行 + Content-Length + JSON body，零第三方依赖）；监听所有网卡但在 accept 阶段拒绝非局域网/回环对端。
- 请求头 `Authorization: Luma <token>` 鉴别设备与撤销状态。
- `/v1/sync` 与 `/v1/transfer/*` 的请求和响应 body 均为 **AES-256-GCM** `{nonce, ciphertext}`（密钥为配对密钥经 HKDF 派生，nonce 每请求唯一）；同步 AAD=`/v1/sync`，传输 AAD=请求目标含查询串。局域网嗅探也拿不到明文。
- 文件传输复用同步服务的同一端口（`/v1/transfer/*`，Mac 端口 47821 优先、占用时回退临时端口）；Android 在进程存活且已配对期间运行轻量接收服务（随机高位端口），**运行期间广播 `_luma._tcp`**（`role=android`，SRV 端口=传输端口），同步信封仍带 `transferPort` 供旧 Mac 与回退。Mac→Android 发送按「新鲜发现端点优先 → 同步缓存 → 过期发现」，`announce` 阶段网络错误可回退另一来源端点，之后固定端点；Android→Mac 发送按候选链（发现 → 最近成功 → 初始地址），仅 announce 阶段网络错误换候选，announce 回包 AEAD 验证后固定端点并刷新最近成功端点；同步与传输的 401 都清配对、停止接听与广播；发送失败在 UI 标错并写入失败记录，不静默；24h TTL 只是在线提示，不阻止发送。发现信息未认证，只作路由提示；TXT 不含密钥，请求仍走 token + AEAD（详见 [transfer-protocol.md](transfer-protocol.md) §1–§2）。

### 4.3 同步模型：全量快照 + 每条 LWW

数据集定义（`dataset key → 记录类型`）：

| 数据集 | 记录 id | payload |
| --- | --- | --- |
| `calendar.events` | 事件 UUID | Mac 端 `LumaCalendarEvent` 原字段 |
| `stocks.watchlist` | canonical 代码（如 `0700.HK`） | symbol/providerCode/name/marketName/currency（**不带缓存行情**） |
| `stocks.colorTheme` / `stocks.dataSource` | 单例 | 枚举字符串 |
| `twofactor.accounts` | 账户 UUID | Mac 端 `TwoFactorAccount` 原字段 |
| `twofactor.secrets`（**可选，默认关闭**） | 账户 UUID | Base32 密钥字符串 |

Android 客户端自 1.2.0 起不包含天气模块，因此不上报/不应用 `weather.*` 数据集；Mac 端按缺失数据集前向兼容处理。

统一信封：

```jsonc
{
  "protocol": 1,
  "deviceId": "uuid", "deviceName": "Pixel", "platform": "android",
  "appVersion": "1.0",
  "datasets": {
    "calendar.events": {
      "records": [
        { "id": "…", "updatedAt": 1765400000.0, "deletedAt": null,
          "payload": { "title": "…", "date": 1765410000.0, "reminderLead": 15, "createdAt": … } }
      ]
    }
  }
}
```

- `POST /v1/sync`：请求 = 我方全量状态，响应 = **服务端合并后的全量状态**；客户端收到后再跑一次幂等 merge 并应用。两端本地跑同一个 **merge 函数**（每条按 `updatedAt` 大者胜，`deviceId` 字典序破平，再平局比 payload 规范 JSON；墓碑视为 payload={}；`deletedAt` 非空即墓碑，墓碑保留 30 天后清理）。
- Android 信封头部可选携带 `transferPort`（传输服务监听端口；未监听时省略），Mac 据此记录传输端点（`source=sync`，作为发现失败/旧 Android 的回退）；缺失时按前向兼容忽略，不影响合并。
- 应用合并结果时，`calendar.events` / `twofactor.accounts` 整体替换；`stocks.watchlist` 应用赢家的元数据，但保留本地行情/快照缓存（快照数据不同步）。
- 走全量而非增量的理由：单端全部记录 < 100KB，快照简单可靠、免掉游标/断点续传的整类 bug；个人场景（1 台 Mac + 1~2 台手机）够用且更好调试。
- **Mac 端存储格式零改动**：`SyncEngine` 订阅现有 store 的变更，维护旁路元数据（`id → updatedAt`、已见 id 集合），diff 出「新增/修改/删除」，删除由「上次已见但现在不在 store 里」推导出墓碑。
- 触发时机：Android 冷启动进入前台时自动同步一次 + 手动下拉/按钮；可选「前台期间每 5 分钟」；配对、同步、传输发起前先做 NSD 发现（3 秒超时）。Mac 端不做推送/常驻连接，等 Android 下次来取；Mac 应用启动即开始 Bonjour 浏览（发现手机传输服务），退出时停止，浏览本身不建立连接。**2FA 密钥数据集**需 Android 与 Mac 两侧开关都打开才参与同步；开关只由各端的模块偏好持有，两端 UI 都有显眼说明。

### 4.4 一致性保障（关键工程手段）

Swift 与 Kotlin 两份 merge 实现必须字节级同义：定义一组**共享 fixtures**（`docs/fixtures/sync/*.json`：空集、并发修改、墓碑复活、时钟回拨、未知字段…），两端单测各自断言「输入同一对快照 → 输出同一结果」。这比口头约定可靠，也是未来改协议的回归基线。

## 5. Mac 端改动清单

| 项 | 内容 |
| --- | --- |
| 改 `SyncServer.swift` | NWListener HTTP/1.1 子集 + 路由 + 鉴权 + 限速；优先固定端口 47821（占用回退 `.any`），监听代际安全；Bonjour 广播改为契约规定的实例名与 TXT；仅 ready 后开启配对会话/通知就绪 |
| 新增 `SyncEngine.swift` | 数据集快照构建 + LWW merge + 旁路元数据（约 300 行） |
| 新增 `SyncPairing.swift` | 配对码、二维码（CoreImage 自带生成器）、设备表钥匙串读写；`SyncLocalAddress.ipv4()` 按活动接口/私网优先；配对会话 `expiresAt = createdAt + 600s` |
| 新增 `SyncSettingsView.swift` | 「局域网同步」设置节：开关、二维码、三行手动文本、真实剩余有效期、设备列表 |
| 新增 `EndpointDiscovery.swift` | `SyncBonjour` 纯函数（服务类型/实例名/TXT 构造与解析、TXT 值大小写归一、sockaddr→IP、地址排序）+ `AndroidEndpointDiscovery`（`NetServiceBrowser` 浏览 `_luma._tcp`、`NetService` 解析、TXT 按 `id`/`role` 匹配、地址校验、日志） |
| 改 `TransferService.swift` / `TransferPluginView.swift` | 文件/文本收发、会话状态机、传输记录与通知；复用同一端口与加密通道；**两份端点并存**（`sync`/`discovery` 分 key 持久化，旧 key 镜像当前最佳、旧 JSON 迁移），主端点「新鲜发现 → 同步 → 过期发现」+ 另一来源作为回退；`announce` 阶段网络错误回退、`chunk`/`finish` 固定端点；发送成功后刷新所用端点；发送失败在 UI 标错不静默 |
| 改 `AppDelegate.swift` | 启动时 `startDiscovery()`，退出时 `stopDiscovery()` |
| 改 `SettingsView.swift` | 挂载新设置节与传输插件入口 |
| 改 `Resources/Info.plist` | `NSLocalNetworkUsageDescription` 补充文件传输/发现说明（`NSBonjourServices` 已有 `_luma._tcp`） |
| 新增测试 | `SyncMergeTests`/`SyncApplyTests` + 共享 fixtures + `TransferProtocolTests` + `EndpointDiscoveryTests.swift`（TXT/匹配/地址/固定端口状态机/配对过期/双端点存储与主备/旧数据迁移）+ `TransferFallbackTests.swift`（注入 HTTP transport 验证 announce 回退、401/非 2xx/校验失败/被拒不换端点、chunk 不切端点） |
| 不动 | 现有所有存储格式、2FA 钥匙串条目、其他插件 |

仍保持零第三方依赖。

## 6. 四插件移植要点

| 插件 | 移植策略 |
| --- | --- |
| 日历 | 农历：内置 1900–2100 年表（`LunarTableLookup`，从 Apple `Calendar(.chinese)` 逐日导出核对；因 `android.icu.util.ChineseCalendar` 在 2027 春节等边界年份比 Apple/官方历法晚一天，不能直接用）；节气：移植 2000–2099 系数表与 pinned 修正（纯数据）；节假日：内置 2025/2026 表（与 Mac 同步更新）；事件 JSON 字段与 Mac 完全一致；提醒用 AlarmManager（`setExactAndAllowWhileIdle`，Android 12+ 引导用户授权精确闹钟，拒绝则降级 inexact） |
| 股票 | 移植代码解析器（SS/SZ/HK/US 规则）与三条行情链路（eastmoney 延迟行情 + 腾讯 K 线 + 新浪兜底）；自选列表同步；走势图 Compose Canvas 重画 |
| 两步验证 | RFC 4238/6238 纯 Kotlin（SHA-1/256/512、4–10 位、1–600 秒周期，含 RFC 测试向量）；otpauth:// 解析器按 Mac 逻辑移植（含迁移码/HOTP 的明确报错）；密钥存 Keystore 加密文件；相机扫码（CameraX + zxing） |
| 文件传输 | 复用同步配对/加密：announce/chunk/finish 会话状态机、4 GiB 上限、SHA-256 校验、净化去重命名、进程存活期间的接收服务并广播 `_luma._tcp`；Mac 通过发现 + 同步缓存寻址；记录仅本地展示，不参与同步 |

## 7. 里程碑

1. **M1 Android 本地可用**：工程骨架 + 四插件完整功能（无同步）。可附带一个一次性「导入 Mac 导出配置文件」（复用现有 `SettingsBackup` JSON，日历/股票立即可迁，2FA 密钥不含在内）。
2. **M2 局域网同步**：Mac 服务端 + 配对 + 双向同步 + 共享 fixtures 一致性测试。
3. **M3 打磨**：2FA 密钥同步开关、日历提醒可靠性、扫码导入体验、发布构建（仓库内 `keys/luma-android.jks` + 公开口令的本地签名，对齐项目「不公证、本地签名」的风格）。

## 8. 风险与权衡

- **2FA 密钥出本机**：即便 E2E 加密，也是新的攻击面。方案是默认关闭、双端显式开启、可随时撤销设备。这是本设计最需要你拍板的点。
- **服务发现与寻址**：已实现 DNS-SD：Mac 广播 `_luma._tcp`（`role=mac`）并优先绑定固定端口 47821，Android 用 `NsdManager` 发现 Mac、配对/同步/传输前按「发现端点 → 最近成功端点 → 配对初始地址」回退（共享 resolver 串行化 NSD 会话 + 1 秒短缓存），仅网络错误换候选、同步与传输 401 都清配对不换地址、仅鉴权成功后更新最近成功端点；Android 传输服务运行期间广播 `role=android`，Mac 用 `NetServiceBrowser` 发现并按 `id` 匹配已配对设备，**`discovery` 与 `sync` 两份端点并存**（新鲜发现优先、同步缓存回退、announce 阶段网络错误回退另一来源）。首次配对仍需二维码/手动文本把密钥经屏幕光学通道传给手机，发现不能替代配对。
- **网络环境限制**：DNS-SD 与直连只在同一二层局域网可靠。AP 隔离、访客 Wi-Fi、跨 VLAN、路由器禁用组播、VPN/代理接管流量时，两端可能互相发现不到或无法直连；此时回退到最近成功端点/配对初始地址，若旧地址也已失效则需重新配对（旧版客户端不支持发现，同样需要重新配对）。Mac 同时接入多个局域网（有线 + Wi-Fi 等）时，配对二维码/手动文本只带其中一个活动私网 IPv4；若手机不在该网段且 mDNS 不可用，也无法直连。Android 模拟器不支持 mDNS，不能作为发现链路验收环境。macOS 15+ 需用户允许 Luma 的本地网络权限（`NSLocalNetworkUsageDescription` 已声明；拒绝后 Bonjour 广播/浏览与局域网连接会失败，但已知 IP 的入站连接可能仍可用）；当前实现发现失败只写日志（`[LumaSync]`），没有 UI 引导/自动重试，需要用户到系统设置授权后重启应用或重新开启同步。部分 Android 厂商（OPPO/一加/vivo 等）默认关闭未知来源应用的 WLAN/联网权限，表现为连接超时；需要用户手动放行。当前 targetSdk 36 通过 `INTERNET` 隐式获得本地网络访问，不申请 `ACCESS_LOCAL_NETWORK`（API 37 起才强制）。配对/同步/传输前若 mDNS 不可用，最多会先等 3 秒发现超时再回退，属预期延迟。
- **实现层面的已知限制**：旧版 Android 客户端没有发现能力，Mac 的 IP 变化或固定端口 47821 被占用回退后，旧客户端只能重新配对；Mac 发现依赖 `NetServiceBrowser`/`NetService`，服务解析失败只记日志（5 秒超时），发现端点超过 24h 未刷新时 UI 显示离线并优先回退同步缓存；同一时刻只运行一个 NSD 发现会话，连续触发会复用 1 秒内的发现结果；API 34+ 的 `ServiceInfoCallback` 回调 Executor 必须常驻（当前用 `mainExecutor`），否则注销后的迟到回调会触发平台 `RejectedExecutionException`（Android 17 真机复现，已修）；`ACCESS_NETWORK_STATE`/`ACCESS_WIFI_STATE` 已声明但当前代码未直接使用（为后续网络切换监听预留）。
- **发现信息的安全边界**：TXT 中的 `id`/`role` 是未经认证的局域网元数据，可被伪造，只用于路由提示；Mac 只向已配对 `deviceId` 的端点发送密文，Android 只接受持有已配对 token 的请求，请求仍走 token + AES-256-GCM，因此伪造广播最多造成发送失败/拒绝服务，不能解密或注入数据。TXT 不放任何密钥/token/proof；候选地址必须通过私网校验（`isLocalHost`），避免被引导到公网。当前 token 与请求仍走明文 HTTP（内容由 AEAD 加密，但 token 本身可被同网嗅探），作为已知风险保留，后续可评估 TLS/pinning。
- **行情上游接口**：非官方公网接口，Android 直连与 Mac 同命，上游变更两端一起修（解析逻辑两端各一份，是移植的主要长期成本）。
- **体积**：Compose 使 APK 约 5–7 MB。若你要压到 <4 MB 只能退回 View 体系（工作量翻倍，不建议）。
- **时钟偏差**：LWW 依赖两端时钟大致准确，个人设备可接受；merge 对时钟回拨场景有 fixture 覆盖，取 updatedAt 最大者，不承诺因果正确。

## 9. 已定决策

1. Android 代码放本仓库 `android/` 目录，协议文档与 fixtures 共享。
2. 2FA 密钥默认不同步；两端分别显式打开开关后才发送/应用，撤销设备即失效。
3. 股票的数据源偏好随同步走，一处选择两端生效；行情/快照数据不参与同步。
4. 不做「从 Mac 导出文件一次性导入」过渡功能，直接走 M2 同步。
5. 界面语言只做中/英，跟随系统。
6. 局域网寻址以 DNS-SD 发现（`_luma._tcp`）+ Mac 固定端口 47821 优先 + 候选回退链为主；二维码/手动文本中的 `host:port` 只作初始回退，不写入设备身份；配对密钥仍只经屏幕光学通道传递；仅鉴权成功后更新最近成功端点，401 清配对并停止传输服务/广播。
