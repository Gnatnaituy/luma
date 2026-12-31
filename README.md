<p align="center">
  <img src="Resources/LumaAppIcon.png" width="120" alt="Luma 应用图标">
</p>

<h1 align="center">Luma</h1>

<p align="center"><strong>轻量、原生、随叫随到的 macOS 工具启动器。</strong></p>

<p align="center">
  <img src="https://img.shields.io/badge/macOS-14.4%2B-000000?logo=apple&amp;logoColor=white" alt="macOS 14.4+">
  <img src="https://img.shields.io/badge/Universal-arm64%20%7C%20x86__64-333333?logo=apple&amp;logoColor=white" alt="Universal">
  <img src="https://img.shields.io/badge/Swift-6.0%2B-F05138?logo=swift&amp;logoColor=white" alt="Swift 6.0+">
</p>

<p align="center">
  <a href="#安装">安装</a> ·
  <a href="#内置插件">插件</a> ·
  <a href="#基本操作">操作</a> ·
  <a href="#隐私与本地数据">隐私</a> ·
  <a href="#开发">开发</a>
</p>

按 `⌥Space` 唤起一个浮动面板，搜 App、搜文件、算数、翻剪贴板历史、取验证码都在同一个输入框里完成。纯 Swift + SwiftUI + AppKit，没有 Electron、WebView 或 JavaScript 运行时。

![Luma 首页](docs/screenshots/home.png)

## 安装

从 [Releases](https://github.com/Gnatnaituy/luma/releases/latest) 下载 DMG，把 **Luma.app** 拖进「应用程序」。

首次打开会被 macOS 拦下，提示「无法验证开发者」或「已损坏」。应用使用 ad-hoc 签名、未经 Apple 公证，这是预期行为，不是文件损坏。任选一种方式放行：

- 在「应用程序」里右键点击 Luma → 选择「打开」→ 在弹窗里再点「打开」；
- 或打开「终端」执行 `xattr -dr com.apple.quarantine /Applications/Luma.app`。

Luma 常驻菜单栏，默认快捷键 `⌥Space`，退出入口在菜单栏图标里。首次使用粘贴或读取选中文本前，需要在「系统设置 → 隐私与安全性 → 辅助功能」中启用它。

### 从源码安装

```bash
git clone https://github.com/Gnatnaituy/luma.git
cd luma
./scripts/install-app.sh      # 构建、签名并替换 /Applications/Luma.app
./scripts/build-dmg.sh        # 打出可分发的通用二进制 DMG
```

需要 macOS 14.4 或更高版本，以及 Swift 6.0+（Xcode 16 或 Command Line Tools 16）。

只有 Command Line Tools 时，当前 SDK 的 SwiftUI 把 `@State` 这类属性做成了宏，展开需要 Xcode 才提供的宏插件；构建与测试脚本会自动改用仍以属性包装器实现它们的已安装 SDK（见 `scripts/select-sdk.sh`），装上 Xcode 后这一步自动跳过。

## 内置插件

| 插件 | 能力 |
| --- | --- |
| 剪贴板 | 文本、图片、文件和链接历史；搜索、过滤、收藏与快速粘贴 |
| 计算器 | 安全解析四则运算、括号、幂和常用函数，并保存最近结果 |
| 随机密码 | 使用系统安全随机数生成 6–32 位密码 |
| 两步验证 | 生成 TOTP 动态口令；二维码截图与导出文件批量导入，密钥保存在钥匙串 |
| 翻译 | Apple 系统翻译、免费翻译 API 或用户配置的 AI 模型 |
| 编码小助手 | JSON 高亮与格式化、Base64 / URL / Hex / Unicode 编解码、SHA 与 MD5 哈希、命名风格转换、UUID 与时间戳、行处理 |
| 股票盯盘 | 查询 A 股、港股、美股的公网延迟行情与多周期走势 |
| 天气 | 多地点天气、逐小时预报与七日预报 |
| 日历 | 查看公历、农历、节气、传统节日和节假日安排，添加带提醒的本地事件；支持重复事件、`.ics` 导入导出与节假日数据更新 |
| 文件传输 | 与已配对的 Android 手机在局域网内互发文件与文本片段，收发全程加密 |
| 截图 | 区域、窗口、全屏与滚动截图；矩形、椭圆、箭头、画笔、文字、马赛克标注；复制到剪贴板并进入历史，或保存为 PNG |

Luma 还有一个轻量的 Android 客户端（`android/`，Kotlin + Compose），移植日历、股票、两步验证三个插件并支持与 Mac 互传文件，通过局域网与 Mac 端双向同步，无需云端账号。Android 端支持从系统分享面板直接把文本/文件分享到 Luma 发给 Mac、快捷设置磁贴触发同步，设置页带连接诊断（端点/seed/错误重试/厂商联网权限提示）。两端通过 Bonjour/NSD 在局域网内互相发现（服务类型 `_luma._tcp`），Mac 优先使用固定端口 47821；路由器 DHCP 换 IP 后，Android 端按「发现端点 → 最近成功端点 → 配对时的初始地址」自动重试，通常无需重新配对。设计与协议见 [docs/android-design.md](docs/android-design.md)、[docs/sync-protocol.md](docs/sync-protocol.md) 与 [docs/transfer-protocol.md](docs/transfer-protocol.md)。

搜索支持中文拼音与首字母、模糊匹配和最近使用频率加权；文件搜索在 Spotlight 无结果时会回退扫描常用目录。Finder 等应用右键 →「共享 / Share」中可直接选择 **Luma** 把文件或文本发送到已配对手机（macOS Share Extension，内嵌在 `Luma.app/Contents/PlugIns/LumaShare.appex`）；右键 →「服务」菜单也提供「用 Luma 发送到手机」与「用 Luma 翻译」，并支持 `luma://translate?text=…`、`luma://send?text=…`、`luma://plugin?name=…`、`luma://share?session=…` 链接。若共享菜单没有出现 Luma，可在共享菜单底部「编辑扩展…」或「系统设置 → 通用 → 登录项与扩展 → 共享」中启用。

编码小助手把 28 个工具按 JSON / 编码 / 哈希 / 命名 / 生成 / 文本分页，输入与输出都带 JSON 语法高亮，结果可以一键「交换」回输入做连续处理：

![编码小助手](docs/screenshots/toolbox.png)

剪贴板历史支持文本、图片、文件和链接；双击或 `Enter` 会隐藏 Luma、恢复原窗口并粘贴。图片条目默认按大图铺开显示，不用点开就能大致看清截图内容，也能在「剪贴板设置 → 图片预览」里切回紧凑缩略图。文本与链接全局去重，图片按内容哈希去重，默认保留 3 个月（收藏不受限）。两步验证支持 SHA-1 / SHA-256 / SHA-512 与自定义周期，二维码截图由系统 Vision 在本机解析，密钥只写入钥匙串。翻译优先取唤起前选中的文本，没有选中文本时再读剪贴板，中文默认译英、其他语言默认译中。日历可以在任意日期上添加事件，按「准时 / 提前 5 分钟 / 15 分钟 / 30 分钟 / 1 小时 / 1 天」设置提醒，到点由系统通知送达；事件与提醒只保存在本机。

![剪贴板](docs/screenshots/clipboard.png)

设置页分为「应用设置」与「插件设置」两组，可以启用停用插件、修改搜索关键词、绑定关键词快捷键，以及配置菜单栏图标、面板透明度、最近使用布局、登录时启动、语言和配置导入导出；应用设置里也可以手动检查 GitHub Releases 更新。「应用设置」里的「局域网同步」开启后，Mac 端在局域网内提供加密同步服务：默认优先监听固定端口 47821（被占用时回退系统分配的临时端口），并通过 Bonjour 广播 `_luma._tcp`。用 Android 客户端扫二维码（或无相机时粘贴三行手动文本：地址、密钥、`mac=`）配对后，日历事件、股票自选与两步验证账户即双向同步（手机新增的也会回到 Mac）。手机端用 Android NSD 发现 Mac 的当前地址，发现失败时回退到最近成功端点与配对时的初始地址；Mac 端用 Bonjour 发现手机广播的传输服务来发送文件，并保留同步时记录的端点作为回退（发现服务消失或 announce 网络失败时自动切换）。配对失效（401）时手机端会清空配对并停止接收服务与广播，提示重新配对。两步验证密钥默认不同步，需要两端分别显式打开开关，且随时可以撤销设备。

![设置](docs/screenshots/settings.png)

## 基本操作

| 操作 | 按键或方式 |
| --- | --- |
| 唤起或隐藏 Luma | `⌥ Space` |
| 移动选择 | `↑` / `↓` |
| 打开或执行 | `Enter` |
| 返回上一层 | `Esc` |
| 展开结果操作 | `→` |
| 打开上下文菜单 | 鼠标右键 |
| 翻译输入换行 | `Shift Enter` |
| 粘贴剪贴板条目 | `Enter` 或双击 |
| 截图（默认 `⌃⇧A`，可在设置中修改） | 拖动框选（红色选区框）后先显示「矩形/画笔/编辑/复制/滚动截图/取消」工具栏，点击「编辑」或按 `Enter` 打开独立标注编辑窗，选区覆盖层随即关闭；`⌘S` 保存，`Esc` 取消 |

搜索结果统一支持打开或复制，App 与文件还能复制路径并在 Finder 中显示。首页把最近打开的插件与 App 排成网格，可平铺混排或分组展示。全局快捷键与插件关键词都可以在设置里改；快捷键走 Carbon Hot Key，本身不需要辅助功能权限。

## 隐私与本地数据

Luma 只在使用对应能力时访问系统服务或网络：辅助功能用于粘贴与读取选中文本，通知用于送达日历事件提醒与文件接收提醒，屏幕录制仅用于用户主动触发的截图，钥匙串保存 AI API Key、两步验证密钥以及局域网同步的配对密钥/设备表；网络仅用于请求股票、天气、用户配置的 AI 服务、在局域网内发现已配对设备（Bonjour/NSD）、在与已配对 Android 设备之间传输同步/文件数据，以及手动检查节假日数据更新和应用版本更新。截图只在本机处理；保存文件时写入用户选择的位置。

| 数据 | 存储位置 |
| --- | --- |
| 剪贴板历史与图片 | `~/Library/Application Support/Luma/Clipboard`（不参与系统备份） |
| 插件与应用设置 | `UserDefaults` |
| 日历事件、最近使用记录 | `~/Library/Application Support/Luma/State/calendar-events.json`、`recent-usage.json`（带版本号；旧版 `UserDefaults` 自动迁移） |
| 节假日数据覆盖（在线更新后） | `~/Library/Application Support/Luma/holidays.json` |
| AI API Key、两步验证密钥、局域网同步配对密钥与设备表 | macOS 钥匙串 |
| 局域网同步/文件传输端点缓存（发现与同步两份最近地址与端口） | `UserDefaults`（不含密钥） |
| 文件传输接收目录 | `~/Downloads/Luma` |
| 截图输出 | 复制到系统剪贴板并进入本机剪贴板历史；另存的 PNG 写入用户选择的位置 |

配置导出包含快捷键、插件设置、自选股票、天气地点、日历事件、最近使用记录，以及同步/文件传输的开关状态，不包含钥匙串中的任何密钥。二维码只在本机用 Vision 识别，不会上传。选择 AI 翻译时，Luma 会把待翻译文本发往用户配置的接口；选择免费翻译 API 时，则发往 Google 翻译的公开网页接口。

局域网同步不经过任何云服务：配对密钥通过二维码或三行手动文本在屏幕间传递，同步与传输内容全部 AES-256-GCM 加密；已配对设备列表可在设置中随时撤销，并显示在线/离线状态（基于最近 24 小时内的同步或发现时间）。设备发现（Bonjour/NSD）只公开设备 ID、角色、协议版本与地址端口信息（TXT 不含端口/密钥），不包含密钥、token 或配对证明；发现结果只作为地址提示，实际请求仍要 token 鉴权与加密。请求头中的配对 token 与请求目标在局域网内走明文 HTTP，因此请只在可信局域网内开启同步（内容本身不会被同网嗅探者解密）。固定端口 47821 被占用时 Mac 会自动改用临时端口，新客户端通过发现或同步缓存跟随。「文件传输」插件走同一条加密通道：手机发来的文件落在 `~/Downloads/Luma`，文本片段自动进剪贴板；文件也可以从 Mac 拖到插件页直接发往手机。手机端需保持 Luma 进程存活并已配对（接收服务运行中），Mac 才能发现并发送。

辅助功能授权与应用的身份和安装路径绑定，日常使用请保持 `/Applications/Luma.app`，避免重复授权或权限失效。

## 开发

```bash
./scripts/test-core.sh     # 完整测试套件（等价于 swift test）
./scripts/build-app.sh     # 生成本地签名的应用目录，产物在 dist/Luma.build
./scripts/build-app.sh --universal   # 同时编译 arm64 与 x86_64
```

可选公证：安装 Developer ID Application 证书并保存 notarytool profile 后，用 `SIGN_IDENTITY="Developer ID Application: …" NOTARY_PROFILE=luma-notary ./scripts/build-dmg.sh` 签名、公证并 staple；不设置时保持现有 ad-hoc 签名流程。

项目使用 Swift Package Manager，不依赖任何第三方软件包。

```text
Sources/Luma/
├── AppDelegate.swift        # 生命周期、窗口与依赖装配
├── Launcher*.swift          # 启动器状态、搜索、会话与界面
├── Plugin.swift             # 插件类型与统一元数据（CommandCatalog）
├── *PluginView*.swift       # 各插件的原生 SwiftUI 界面
├── *Service.swift           # 日历、股票、天气与 AI 服务
├── Clipboard*.swift         # 剪贴板采集、粘贴与本地存储
├── Sync*.swift              # 局域网同步：合并引擎、HTTP 服务、配对与设置
├── EndpointDiscovery.swift  # Bonjour 发现：服务/TXT 构造、Android 端点发现
├── Transfer*.swift          # 文件传输：收发会话、端点缓存、命名/校验与插件界面
├── Screenshot*.swift        # 截图：截屏服务、覆盖层、标注编辑器与设置
├── Annotation*.swift        # 标注画布与共享 CoreGraphics 渲染/导出
├── Scroll*.swift            # 滚动截图控制条与纯逻辑拼接引擎
├── SettingsView.swift       # 分类设置界面（按分区拆分到 Settings*.swift）
├── SearchMatcher.swift      # 拼音/模糊/纠错搜索匹配
├── VersionedJSONFile.swift  # 带版本号的本地 JSON 状态文件
├── SystemIntegration.swift  # 系统服务菜单与 luma:// URL 命令
├── HolidayDataStore.swift   # 可更新的节假日数据
├── CalendarICS.swift        # .ics 导入导出
├── UpdateChecker.swift      # GitHub Releases 更新检查
└── Localization.swift       # 中文与 English 本地化

Tests/LumaTests/             # 核心、日历、性能、同步/传输与功能测试
Sources/LumaShareExtension/ # macOS Share Extension（Finder 右键共享菜单）
android/                    # Android 客户端（Kotlin + Compose，含架构契约与共享 fixtures 测试）
scripts/                     # 构建、打包、安装与测试脚本
Resources/                   # Info.plist 与应用图标
docs/                       # 设计方案、同步/传输协议与共享 fixtures
docs/screenshots/           # README 截图
```

`CommandCatalog` 是插件元数据的唯一来源。插件都是编译期原生模块，不加载第三方网页或运行时插件代码。

## 已知限制

- 默认构建未经 Apple 公证，首次启动需要手动放行（见[安装](#安装)）；开发者可用上述 `SIGN_IDENTITY`/`NOTARY_PROFILE` 自行公证。应用内「检查更新」只手动请求 GitHub Releases，不会后台上报版本。
- 股票和天气依赖公网服务，可能延迟、中断或受上游字段变化影响；自动模式会在失败时尝试其他来源。行情仅用于信息展示，不构成投资建议。
- 免费翻译 API 使用 Google 翻译的公开网页接口（非官方、无需 API Key），可能受限流或上游变更影响；不可用时错误会直接显示，可切换回系统翻译或 AI 模型。
- 日历中的法定节假日与调休安排内置 2025、2026 年，可在日历右上角菜单「更新节假日数据」从仓库 `Resources/holidays.json` 在线更新（保存为本地覆盖文件；离线时仍用内置或上次更新的数据），其他年份显示周末、农历与传统节日；节气覆盖 2000–2099 年。重复事件暂不支持结束日期与按周几多选；Mac 会为重复事件预排接下来的若干次通知（上限 60 条），Android 端目前只为首次发生排期提醒。
- 日历事件提醒依赖系统通知权限：关闭通知后事件仍会保存，但不会弹出提醒；删除事件会同时取消尚未触发的提醒。
- **局域网发现与直连的网络前提**：Bonjour/NSD 与直连只在同一局域网（同一二层广播域）内可靠。开启 AP 隔离（客户端隔离）的路由器、访客 Wi-Fi、跨 VLAN/子网、关闭组播的网络，或启用 VPN/代理接管流量时，两端可能互相发现不到或无法直连；此时会回退到最近成功端点与配对初始地址（Mac 发送在 announce 网络失败时会回退另一来源端点：发现 ↔ 同步缓存），若旧地址也已失效则需重新配对（旧版 Android 客户端不支持发现，同样需要重新配对）。每次配对、同步、传输前最多先等 3 秒做 NSD 发现；mDNS 不可用时会有这段额外延迟，随后才走回退链。跨 VLAN 场景需要路由器支持 mDNS 反射/Discovery Proxy。
- **Android 模拟器**：模拟器不支持 mDNS/组播，NSD 发现会失败，只能依赖配对初始地址或最近成功端点；模拟器的 NAT 网络通常也无法直接访问局域网内的 Mac。发现与文件传输请在真机、同一 Wi-Fi 下验证。
- **macOS 本地网络权限**：macOS 15 (Sequoia) 起，应用访问本地网络需在「系统设置 → 隐私与安全性 → 本地网络」中允许 Luma；拒绝或未授权时 Bonjour 广播/浏览与局域网连接会失败（`Info.plist` 已声明用途）。首次使用相关功能时系统可能弹出本地网络权限提示。当前发现失败只写本地日志（`[LumaSync]`），没有弹窗引导或自动重试；授权后如仍发现不到，请重新开启「局域网同步」或重启 Luma。
- **Android 厂商联网权限**：部分 OPPO/一加/vivo 等机型默认禁止未知来源应用使用 WLAN/本地网络，表现为连接超时或发现不到 Mac；需在系统设置中允许 Luma 的无线数据/本地网络访问。Android 17 对 targetSdk 37+ 的应用强制本地网络权限，当前版本 targetSdk 36，通过 `INTERNET` 获得本地网络访问。
- **文件传输可用性**：Mac 向 Android 发送文件需要手机端 Luma 进程存活且已配对（接收服务运行中）。手机锁屏/杀进程后可能发送失败；Mac 会先在 announce 阶段对网络错误回退另一来源端点（发现 ↔ 同步缓存），仍失败则在传输记录标错并显示原因（不静默），重新打开手机端 Luma 或同步一次即可恢复。手机端收到 401 会清空配对并停止接收服务与广播；Mac 端随后发送会收到 401 失败并在传输记录显示错误。24 小时「在线」提示只是基于最近同步/发现时间的估计，不代表设备一定可达。
- **发现信息的安全边界**：Bonjour/NSD 广播未经认证，同一局域网内的其它主机可以伪造 `_luma._tcp` 广播（包括冒用已配对设备的 ID）。这最多把发送引导到错误地址或造成失败，无法解密或篡改内容（请求仍需 token 与 AES-256-GCM）；但同网嗅探者可以看到明文 HTTP 头里的配对 token（见「隐私与本地数据」），因此建议在可信局域网内使用，不要在不信任的公共 Wi-Fi 上开启局域网同步。
- **固定端口**：47821 被其它程序占用时 Mac 会回退到临时端口；新客户端可通过发现或同步缓存自动跟随，旧版客户端、或 mDNS 不可用且缓存已过期时，需要重新配对。
- **截图权限与兼容性**：首次使用截图需要在「系统设置 → 隐私与安全性 → 屏幕录制」中允许 Luma；切换签名身份或重装后可能需要重新授权。受系统保护（DRM）的窗口可能截到黑屏。
- **截图滚动拼接**：滚动截图采用手动上下滚动 + 自动拼接，只支持单个显示器内的选区；反复滚回已捕获区域不会重复追加，超出已捕获范围会向顶部或底部补齐。懒加载/虚拟列表、固定表头表尾、动画或快速滚动可能导致暂停或拼接不完整，检测异常时会暂停并保留当前结果；最大高度约 16,384 px。不支持横向滚动拼接。
- **截图输出**：截图复制后进入剪贴板历史，受既有保存时长与存储上限管理；长截图可能触发较旧未收藏图片的清理，重要长图建议另存为 PNG。不支持 OCR、翻译、录屏、贴图置顶；Android/Windows 端当前不含截图功能。
- **多网卡/多网段**：Mac 同时接入多个局域网（如有线 + Wi-Fi、Thunderbolt 网桥）时，配对二维码/手动文本只带其中一个活动私网 IPv4（优先活动 `en*` 网卡）；若手机不在该网段且 mDNS 发现不可用，则无法直连。请让两端处于同一网段，或依赖 Bonjour/NSD 发现当前可达地址。
