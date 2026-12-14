# Luma Android 客户端设计方案

> **状态（2026-12-12）**：方案已确认并已落地。同步协议规范定稿于 [sync-protocol.md](sync-protocol.md)（含 11 个共享合并 fixtures，Swift/Kotlin 双端单测共用）；文件传输协议见 [transfer-protocol.md](transfer-protocol.md)。Mac 端同步/传输层、Android 客户端四个模块（日历/股票/两步验证/传输）与设置页均已实现。决策记录：仓库内 `android/` 目录、全部数据双向同步、不做过渡导入、中英双语。

目标：一个轻量的原生 Android 端，与 macOS 版通过局域网双向同步数据，并复用同一条配对/加密通道互传文件；移植日历、股票、两步验证三个插件，外加文件传输。

---

## 1. 现状盘点（决定方案的硬事实）

| 数据 | Mac 端现状 | 同步涉及内容 |
| --- | --- | --- |
| 日历事件 | `[LumaCalendarEvent]`（UUID/title/date/reminderLead/createdAt）存 UserDefaults `luma.calendar.events.v1` | 事件全量，双向增删改 |
| 农历/节气/节假日 | `LumaCalendarData` 纯本地计算：农历走系统 ChineseCalendar，节气是 2000–2099 系数表 + 少量 pinned 修正，节假日 2025/2026 内置表 | 不需要同步，直接移植算法与表 |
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
┌────────────────────── macOS (Luma) ──────────────────────┐
│ 现有 store（UserDefaults / Keychain，格式不变）           │
│        ▲ 观察/diff                    ▲ 读写               │
│ SyncEngine（新增）── 生成/合并数据集 ── SyncServer（新增） │
│                                        NWListener, HTTP   │
│                                        Bonjour 广播       │
└────────────────────────┬─────────────────────────────────┘
                    局域网  AES-256-GCM 加密的 JSON
                         │ 配对：Mac 出二维码，Android 扫
┌────────────────────────┴─────────────────────────────────┐
│ Android（新增 android/ 工程）                             │
│ SyncClient ── MergeEngine（与 Mac 端语义一致的 LWW）      │
│ 本地 FileStore（JSON 文件，字段与 Mac 端兼容）             │
│ 2FA 密钥 → Android Keystore 加密文件                      │
│ 股票 → 直连公网 API；日历 → 移植的本地算法                  │
└──────────────────────────────────────────────────────────┘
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
| minSdk | 26（Android 8.0） | `android.icu.util.ChineseCalendar`（API 24+）满足农历需求；覆盖 >97% 设备 |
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
    ├── sync/        # 配对、SyncClient、MergeEngine、SyncCoordinator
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

### 4.1 服务发现与配对

1. Mac 设置页新增「局域网同步」：开关（**默认关闭**）、配对二维码、已配对设备列表（可撤销）。
2. 开启后：`NWListener` 监听随机高位端口，Bonjour 广播 `_luma._tcp`。v1 的首次配对地址来自二维码/手动输入；密钥必须经屏幕光学通道传递，因此不依赖 NSD（`NsdManager` 仅在未来作为可选的地址刷新手段）。
3. 配对二维码内容：`luma://pair?v=1&host=<ip>&port=<port>&key=<base64url 32字节密钥>&mac=<mac端deviceId>`；密钥 10 分钟过期，同一会话每分钟最多 5 次尝试。同屏提供可复制的「IP:端口 / key / mac=」文本，供无相机场景手动输入。
4. Android「设置 → 局域网同步 → 连接 Mac」：扫码（或手动粘贴兜底）→ `POST /v1/pair`，请求体携带 `deviceId/deviceName/platform` 与 HMAC-SHA256 proof；key 本身不出现在网络上。Mac 校验通过后返回 24 字节 token（不是共享密钥）。
5. 之后双方各自保存：Mac 存钥匙串 `app.luma.launcher.sync` / `devices`，Android 存 Keystore 加密文件。撤销 = 删除条目，token 立即失效（401）。

### 4.2 传输与加密

- HTTP/1.1 子集（Mac 端手写解析：请求行 + Content-Length + JSON body，零第三方依赖）；监听所有网卡但在 accept 阶段拒绝非局域网/回环对端。
- 请求头 `Authorization: Luma <token>` 鉴别设备与撤销状态。
- `/v1/sync` 与 `/v1/transfer/*` 的请求和响应 body 均为 **AES-256-GCM** `{nonce, ciphertext}`（密钥为配对密钥经 HKDF 派生，nonce 每请求唯一）；同步 AAD=`/v1/sync`，传输 AAD=请求目标含查询串。局域网嗅探也拿不到明文。
- 文件传输复用同步服务的同一端口（`/v1/transfer/*`）；Android 在进程存活期间运行自己的轻量接收服务，端口随同步信封 `transferPort` 提供给 Mac。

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
- 应用合并结果时，`calendar.events` / `twofactor.accounts` 整体替换；`stocks.watchlist` 应用赢家的元数据，但保留本地行情/快照缓存（快照数据不同步）。
- 走全量而非增量的理由：单端全部记录 < 100KB，快照简单可靠、免掉游标/断点续传的整类 bug；个人场景（1 台 Mac + 1~2 台手机）够用且更好调试。
- **Mac 端存储格式零改动**：`SyncEngine` 订阅现有 store 的变更，维护旁路元数据（`id → updatedAt`、已见 id 集合），diff 出「新增/修改/删除」，删除由「上次已见但现在不在 store 里」推导出墓碑。
- 触发时机：Android 冷启动进入前台时自动同步一次 + 手动下拉/按钮；可选「前台期间每 5 分钟」；Mac 端不做推送/常驻连接，等 Android 下次来取。**2FA 密钥数据集**需 Android 与 Mac 两侧开关都打开才参与同步；开关只由各端的模块偏好持有，两端 UI 都有显眼说明。

### 4.4 一致性保障（关键工程手段）

Swift 与 Kotlin 两份 merge 实现必须字节级同义：定义一组**共享 fixtures**（`docs/fixtures/sync/*.json`：空集、并发修改、墓碑复活、时钟回拨、未知字段…），两端单测各自断言「输入同一对快照 → 输出同一结果」。这比口头约定可靠，也是未来改协议的回归基线。

## 5. Mac 端改动清单

| 项 | 内容 |
| --- | --- |
| 新增 `SyncServer.swift` | NWListener HTTP/1.1 子集 + 路由 + 鉴权 + 限速（约 400 行） |
| 新增 `SyncEngine.swift` | 数据集快照构建 + LWW merge + 旁路元数据（约 300 行） |
| 新增 `SyncPairing.swift` | 配对码、二维码（CoreImage 自带生成器）、设备表钥匙串读写（约 150 行） |
| 新增 `SyncSettingsView.swift` | 「局域网同步」设置节：开关、二维码、设备列表 |
| 新增 `TransferService.swift` / `TransferPluginView.swift` | 文件/文本收发、会话状态机、传输记录与通知；复用同一端口与加密通道 |
| 改 `SettingsView.swift` | 挂载新设置节与传输插件入口 |
| 新增测试 | `SyncMergeTests`/`SyncApplyTests` + 共享 fixtures + `TransferProtocolTests` |
| 不动 | 现有所有存储格式、2FA 钥匙串条目、其他插件 |

仍保持零第三方依赖。

## 6. 四插件移植要点

| 插件 | 移植策略 |
| --- | --- |
| 日历 | 农历：`android.icu.util.ChineseCalendar`（系统自带，与 Mac 的 `Calendar(.chinese)` 同源算法）；节气：移植 2000–2099 系数表与 pinned 修正（纯数据）；节假日：内置 2025/2026 表（与 Mac 同步更新）；事件 JSON 字段与 Mac 完全一致；提醒用 AlarmManager（`setExactAndAllowWhileIdle`，Android 12+ 引导用户授权精确闹钟，拒绝则降级 inexact） |
| 股票 | 移植代码解析器（SS/SZ/HK/US 规则）与三条行情链路（eastmoney 延迟行情 + 腾讯 K 线 + 新浪兜底）；自选列表同步；走势图 Compose Canvas 重画 |
| 两步验证 | RFC 4238/6238 纯 Kotlin（SHA-1/256/512、4–10 位、1–600 秒周期，含 RFC 测试向量）；otpauth:// 解析器按 Mac 逻辑移植（含迁移码/HOTP 的明确报错）；密钥存 Keystore 加密文件；相机扫码（CameraX + zxing） |
| 文件传输 | 复用同步配对/加密：announce/chunk/finish 会话状态机、4 GiB 上限、SHA-256 校验、净化去重命名、进程存活期间的接收服务；记录仅本地展示，不参与同步 |

## 7. 里程碑

1. **M1 Android 本地可用**：工程骨架 + 四插件完整功能（无同步）。可附带一个一次性「导入 Mac 导出配置文件」（复用现有 `SettingsBackup` JSON，日历/股票立即可迁，2FA 密钥不含在内）。
2. **M2 局域网同步**：Mac 服务端 + 配对 + 双向同步 + 共享 fixtures 一致性测试。
3. **M3 打磨**：2FA 密钥同步开关、日历提醒可靠性、扫码导入体验、发布构建（仓库内 `keys/luma-android.jks` + 公开口令的本地签名，对齐项目「不公证、本地签名」的风格）。

## 8. 风险与权衡

- **2FA 密钥出本机**：即便 E2E 加密，也是新的攻击面。方案是默认关闭、双端显式开启、可随时撤销设备。这是本设计最需要你拍板的点。
- **服务发现**：v1 用二维码/手动输入完成首次配对（key 必须经屏幕光学通道），不依赖 NSD；`NsdManager` 仅作为未来可选的地址刷新手段。
- **行情上游接口**：非官方公网接口，Android 直连与 Mac 同命，上游变更两端一起修（解析逻辑两端各一份，是移植的主要长期成本）。
- **体积**：Compose 使 APK 约 5–7 MB。若你要压到 <4 MB 只能退回 View 体系（工作量翻倍，不建议）。
- **时钟偏差**：LWW 依赖两端时钟大致准确，个人设备可接受；merge 对时钟回拨场景有 fixture 覆盖，取 updatedAt 最大者，不承诺因果正确。

## 9. 已定决策

1. Android 代码放本仓库 `android/` 目录，协议文档与 fixtures 共享。
2. 2FA 密钥默认不同步；两端分别显式打开开关后才发送/应用，撤销设备即失效。
3. 股票的数据源偏好随同步走，一处选择两端生效；行情/快照数据不参与同步。
4. 不做「从 Mac 导出文件一次性导入」过渡功能，直接走 M2 同步。
5. 界面语言只做中/英，跟随系统。
