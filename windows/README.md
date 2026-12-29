# Luma for Windows

Rust + CPUI 实现的 Windows 版 Luma：本地优先、纯 CPU 渲染、不依赖 WebView 或运行时，面向个人自用。

![Luma Windows 首页](../docs/screenshots/windows-home.png)

> 截图由 CPUI 离屏渲染器生成（`--demo` 演示数据）。已在 macOS ARM64 上通过 `cargo xwin` 交叉编译出
> Windows x64 的 `luma.exe`，并在 Windows 10 22H2 x64 真机上验证了离屏渲染与真实窗口运行；
> Windows 11 与 ARM64 真机尚未验证。

## 现在能做什么

| 模块 | 已实现能力 |
| --- | --- |
| 启动器与搜索 | 顶部搜索框 / `Ctrl + K` 聚焦；搜索工具页、剪贴板、日历事件、两步验证账户；直接输入算式即时求值；中英文、拼音全拼/首字母、子序列与轻微拼写容错由 `luma-core` 提供；`Esc` 清空搜索 |
| 剪贴板 | 运行期间每 750ms 采集系统剪贴板（文本 / 链接 / 图片）；按内容去重，保留收藏，最多 200 条；筛选、搜索、复制、打开图片/文件、删除、清空未收藏 |
| 日历 | 周一起始的 6×7 月历、今天高亮、事件标记、月份切换；选中日期查看 / 新建 / 删除日程 |
| 两步验证 | TOTP（SHA-1 / SHA-256 / SHA-512）离线生成与倒计时；支持粘贴 `otpauth://` 或手动填写 Base32 密钥；验证码复制不进入剪贴板历史；密钥与账户元数据分离存储 |
| 密码生成 | 安全随机密码，8–64 位与预设长度，字符类型开关、排除易混淆字符、强度提示；复制不进入剪贴板历史 |
| 编码小助手 | JSON 美化 / 压缩、Base64 编码 / 解码、URL 编码 / 解码、Hex 编码 / 解码、SHA-256、MD5、UUID v4、时间戳转换 |
| 设置 | 跟随系统 / 浅色 / 深色主题、昵称、快捷键说明、登录时自动启动（Windows 原生）、数据目录、清空剪贴板未收藏记录、同步状态与设备 ID、关于 |
| 桌面集成 | CPUI 托盘图标、全局快捷键 `Ctrl + Shift + Space`（macOS 预览为 `Cmd + Shift + Space`）、单实例与再次启动唤醒、`--background` 静默启动 |
| 持久化 | 版本化 JSON 原子写入；数据目录自动创建；配置损坏时回退默认值；剪贴板图片按内容哈希落盘 |

更多截图：[剪贴板](../docs/screenshots/windows-clipboard.png) · [日历](../docs/screenshots/windows-calendar.png) · [两步验证](../docs/screenshots/windows-two-factor.png) · [编码小助手](../docs/screenshots/windows-code-toolbox.png) · [密码生成](../docs/screenshots/windows-password.png) · [设置](../docs/screenshots/windows-settings.png) · [深色首页](../docs/screenshots/windows-home-dark.png) · [搜索结果](../docs/screenshots/windows-search.png)

## 立即运行

需要 [Rust](https://rustup.rs/) 与 CPUI 的平台前置条件：

- **Windows**：Rust 工具链，以及 Visual Studio / Build Tools 的“使用 C++ 的桌面开发”（MSVC 链接器）和 Windows SDK。
- **macOS 交叉编译 Windows x64 exe**：`cargo install cargo-xwin --locked`，无需安装 Visual Studio；`cargo xwin` 会自动下载 MSVC CRT 与 Windows SDK 头文件/库，并复用 Rust 自带的 `rust-lld` 链接器。
- **macOS 界面预览**：Xcode Command Line Tools（提供系统字体与链接环境）。当前仓库开发机就用这一方式构建、运行和截图。

```bash
cd windows

# 直接运行（真实数据目录）
cargo run -p luma-app

# 演示数据：只存在内存，不写用户数据目录，不抢全局快捷键
cargo run -p luma-app -- --demo

# 离屏渲染一张 PNG 截图（不需要窗口）
cargo run -p luma-app -- --demo --page=home --snapshot=../docs/screenshots/windows-home.png

# 在 macOS 上直接交叉编译 Windows x64 release exe
# 产物：target/x86_64-pc-windows-msvc/release/luma.exe
cargo install cargo-xwin --locked
cargo xwin build -p luma-app --release --target x86_64-pc-windows-msvc

# 仅做类型检查（ARM64 交叉链接与真机运行尚未验证）
cargo check -p luma-app --target x86_64-pc-windows-msvc
cargo check -p luma-app --target aarch64-pc-windows-msvc
```

常用启动参数：

| 参数 | 作用 |
| --- | --- |
| `--demo` | 使用内置演示数据，不写盘、不启动剪贴板监听/托盘/全局快捷键 |
| `--page=home\|clipboard\|calendar\|twofactor\|password\|code\|settings` | 启动后直接进入某页 |
| `--dark` / `--light` | 覆盖本次主题 |
| `--query=12*8` | 以给定搜索词启动 |
| `--snapshot=/path/file.png` | 使用 CPUI 离屏渲染导出 2520×1640 PNG 后退出，不创建真实窗口 |
| `--background` | 隐藏启动到托盘（登录自启动使用） |
| `--no-tray` / `--no-single-instance` | 调试时关闭托盘或单实例 |

Windows 原生打包（在 Windows 的 PowerShell 中执行，构建 release 并复制到 `dist/`）：

```powershell
cd windows
.\packaging\build-windows.ps1            # 默认 x64
.\packaging\build-windows.ps1 -Arch arm64
```

产物为单个 `luma.exe`，不需要安装 .NET 或 WebView2；Windows 10 22H2 x64 与 Windows 11 x64 均可直接运行，若缺少 MSVC 运行库请安装 VC++ Redistributable。安装器、签名和自动更新还没有做；个人自用可直接运行。`luma.exe` 使用 Windows GUI 子系统，启动不会弹出黑色控制台窗口。

### 开发构建性能

CPUI 是 CPU 软件渲染器。默认 `opt-level=0` 的 debug 构建在 macOS Retina（1260×820 逻辑尺寸）下，一次完整重绘约 **174ms（5–6 fps）**，鼠标悬停和输入会明显卡顿。因此 [Cargo.toml](Cargo.toml) 的 `[profile.dev]` 为应用设置 `opt-level = 2`，`[profile.dev.package."*"]` 为 CPUI/字体/渲染等依赖设置 `opt-level = 3`。修改后 `cargo run -p luma-app -- --demo` 的完整重绘约 **12–13ms（约 78 fps）**，接近 release 的约 9ms；首次构建需要重新编译依赖（本机约 1 分钟），增量开发构建仍然很快。请保留这两个 profile 配置。

需要测量时可以用离屏模式输出每帧耗时：

```bash
LUMA_PROFILE_FRAMES=1 cargo run -p luma-app -- --demo --page=home --snapshot=/tmp/frame.png
```

## 代码结构

```text
windows/
├── crates/
│   ├── luma-core/              # 纯 Rust：模型、存储、计算器、密码、TOTP、日历、编码、搜索
│   ├── luma-sync/              # v2 协议核心：合并、配对、HKDF、AEAD、传输状态机、发现
│   ├── luma-platform-windows/  # Windows 原生适配 + macOS 预览降级
│   └── luma-app/               # CPUI 应用：壳、页面、自绘组件、组合根
├── tests/protocol/             # 协议共享测试说明
├── packaging/                  # Windows 构建脚本
├── Cargo.toml / Cargo.lock     # 工作区与锁定依赖
└── rust-toolchain.toml         # 固定本机可用的工具链
```

依赖方向：`luma-app → luma-core / luma-sync / luma-platform-windows`；`luma-core` 不依赖 UI 或平台，`luma-sync` 不依赖 CPUI 或 Windows API，`luma-platform-windows` 不依赖 CPUI。这样核心逻辑和协议都能在 macOS / Linux 上直接跑测试。

### 关键设计

- **CPUI 立即模式**：`App::ui` 每帧只描述界面和派发交互；业务状态在 `LumaApp` 与各页面状态对象中。`ui()` 一帧可能运行两次，因此计数、写入磁盘和生成数据都不放在绘制路径中。
- **线程**：网络/剪贴板等后台工作用独立线程与 `mpsc` 通道把结果交回 UI，再用 CPUI `Waker` 唤醒重绘；UI 线程不做阻塞等待。
- **密钥**：2FA secret、配对材料等通过 `luma_platform_windows::SecretStore` 保存。Windows 上是当前用户 DPAPI 加密的 `secrets.json`；macOS 只是界面预览用的明文降级实现，UI 会明确警告，不能当作安全存储。
- **剪贴板**：当前用 CPUI/`arboard` 轮询读取系统剪贴板，运行期间工作；没有实现 Win32 `AddClipboardFormatListener` 消息监听，也未做应用退出后的后台采集。验证码与生成密码通过 `copy_sensitive` 不写入历史。
- **界面**：自绘组件与 CPUI 原生控件混用。主色、图标块、卡片、按钮与输入框统一由 `luma-app/src/theme.rs` 和 `ui/components.rs` 提供；页面之间共享同一套间距、圆角与明暗色板。

### 与 v2 同步协议的关系

`luma-sync` 已按 [docs/sync-protocol-v2.md](../docs/sync-protocol-v2.md) 实现并通过共享黄金向量测试，合并引擎通过原有 11 个 v1 fixtures：

- 规范：[sync-protocol-v2.md](../docs/sync-protocol-v2.md)
- 共享向量：[docs/fixtures/protocol-v2](../docs/fixtures/protocol-v2)
- 当前状态：**协议核心已冻结**（配对邀请与 transcript、HKDF 方向材料、AEAD/AAD、v2 同步信封与 LCJ2 规范形、合并、传输状态机、发现与地址选择、Windows 文件名净化等）。
- 尚未接入应用：HTTP/axum 宿主、Windows DNS-SD 注册与发现、配对/传输页面、文件落盘状态机、Mac/Android 的 v2 双栈。因此设置页仍标记为“本地模式”，没有展示虚假的在线设备。

## 测试与验证

```bash
cd windows
cargo test --workspace
cargo check -p luma-app --target x86_64-pc-windows-msvc
cargo check -p luma-app --target aarch64-pc-windows-msvc   # 仅交叉类型检查
```

当前结果：

| 范围 | 结果 |
| --- | --- |
| `luma-app` | 5 passed（剪贴板分类、去重键、主题映射、CLI 页面解析等） |
| `luma-core` | 126 unit + 5 integration passed（含 RFC 4226 / 6238 全向量、存储回退、计算器、密码拒绝采样等） |
| `luma-platform-windows` | 40 unit + 9 integration passed，1 个会修改真实剪贴板的手动测试 ignored |
| `luma-sync` | 29 tests + 1 doc-test passed；读取原始 11 个 v1 merge fixtures 与 v2 黄金向量 |
| Windows x64 release | 通过：macOS `cargo xwin` 交叉链接；Windows 10 22H2 x64 真机上 9 页离屏渲染（2520×1640）与真实窗口（1276×859）运行正常，无缺字、无缺 DLL、无控制台窗口，内存约 28 MB |
| Windows ARM64 type-check | 通过（`cargo check -p luma-app --target aarch64-pc-windows-msvc`，未在 ARM64 真机运行） |

已完成真机冒烟（`--demo` 模式）：离屏渲染 9 页、真实窗口启动与桌面截图、TOTP 验证码生成、计算器搜索、任务栏图标、中英文字体。

尚未做的 Windows 真机验证：真实模式（非 `--demo`）的 DPAPI 实际加解密、托盘/热键/全局快捷键冲突、单实例命名管道、`Launch at login` 注册表实际行为、自启动隐藏窗口、剪贴板历史与图片采集在 Windows 上的表现、CPUI Windows 后端的输入法/无障碍，以及 Windows 11 与 ARM64 真机。若 CPUI 在当前 Windows 后端出现输入法、字体或稳定性问题，可按架构文档切换到 GPUI 或 WinUI 3，协议与核心 crate 不受影响。

## 数据目录与隐私

- Windows 数据目录：`%LOCALAPPDATA%\Luma\`（`state.json`、`secrets.json`、`clipboard/images/`）。
- macOS 预览：`~/Library/Application Support/Luma/`，其中 `secrets.json` 为**未加密的预览格式**，仅用于开发。
- 2FA 账户元数据与 secret 分开存储；生成密码不写盘；验证码/密码复制绕过剪贴板历史；`--demo` 不落盘。
- 应用不包含遥测、账号系统或云端上传。当前版本也不请求任何外部网络（股票/天气/翻译尚未实现）。

## 尚未包含 / 下一步

1. 接入已冻结的 v2 协议：axum HTTP/1.1 宿主、Windows DNS-SD、配对二维码/文本、状态与传输页面；之后完成 Mac 与 Android 的 v2 双栈。
2. 补齐股票、天气、翻译插件（需要新增网络客户端与对应 UI）。
3. 用 CPUI 的 `cpui-notify` 接入日历提醒与文件接收通知；用 `AddClipboardFormatListener` 替代轮询。
4. Windows 10/11 x64 与 ARM64 进一步验收、真实模式系统集成冒烟与便携/安装包分发。
5. 后续可把协议核心封装为稳定 C ABI，再评估让 Mac/Android 共用同一套 Rust 实现；本期不强行做 FFI。

架构决策见 [docs/windows-architecture.md](../docs/windows-architecture.md)。代码与文档中的“已实现”均以本 README 和实际测试为准。
