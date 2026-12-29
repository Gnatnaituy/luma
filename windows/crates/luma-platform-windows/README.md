# luma-platform-windows

Luma Windows 客户端的平台适配层：路径、密钥存储（DPAPI）、剪贴板、打开路径/URL、文件管理器定位、登录时自启。
不依赖 CPUI、Tokio、`luma-core` 或 `luma-sync`，可在普通测试进程中使用。

- **Windows 原生**（`cfg(windows)`）：DPAPI CurrentUser、`ShellExecuteW`、`explorer.exe /select`、`HKCU\...\Run`、系统剪贴板。
- **macOS / 其他宿主（预览降级）**：同一套公开 API，用于 UI 预览和联调；密钥存储是**明文 base64**，明确标记为不安全。

## 依赖

| 依赖 | 用途 |
| --- | --- |
| `serde` / `serde_json` | `secrets.json` 持久化（版本化 JSON） |
| `base64` 0.22 | 密文 / 预览明文的 JSON 编码 |
| `dirs` 7 | 各平台数据/缓存/下载目录，Windows Downloads 走已知文件夹 API |
| `arboard` 3.7（`image-data`） | 剪贴板文本与图片读写（Windows / macOS） |
| `image` 0.25（仅 `png`） | 剪贴板 RGBA8 ↔ PNG 编解码 |
| `windows` 0.62（仅 `cfg(windows)`） | `Win32_Foundation`、`Win32_Security_Cryptography`、`Win32_System_Registry`、`Win32_UI_Shell`、`Win32_UI_WindowsAndMessaging` |

## 公开 API

所有可失败操作统一返回 `Result<T, PlatformError>`。`PlatformError` 实现 `Display + std::error::Error + Send + Sync + 'static`，并 `From<io::Error>` / `From<serde_json::Error>`。

### 路径

```rust
pub fn data_dir() -> PathBuf;       // Win: %LOCALAPPDATA%\Luma；macOS: ~/Library/Application Support/Luma
pub fn cache_dir() -> PathBuf;      // Win: %LOCALAPPDATA%\Luma\cache；macOS: ~/Library/Caches/Luma
pub fn downloads_dir() -> PathBuf;  // Win: <Downloads 已知文件夹>\Luma；macOS: ~/Downloads/Luma
pub fn ensure_dir(path: impl AsRef<Path>) -> Result<(), PlatformError>;
pub fn ensure_data_dir() -> Result<PathBuf, PlatformError>;
pub fn ensure_cache_dir() -> Result<PathBuf, PlatformError>;
pub fn ensure_downloads_dir() -> Result<PathBuf, PlatformError>;
pub const APP_DIR_NAME: &str = "Luma";
```

`data_dir()` / `cache_dir()` / `downloads_dir()` 只计算路径，不创建目录、不触碰磁盘。
Windows 下 `data_dir()` 优先使用 `LOCALAPPDATA` 环境变量（须为绝对路径），缺失时回退到已知文件夹 API / `%USERPROFILE%\AppData\Local`；`downloads_dir()` 使用 `FOLDERID_Downloads` 已知文件夹（跟随 OneDrive/重定向），再回退到 `%USERPROFILE%\Downloads`。

### 密钥存储

```rust
pub struct SecretStore { /* path: PathBuf */ } // Clone + Debug + Default + Send + Sync
impl SecretStore {
    pub fn new() -> Self;                               // data_dir()/secrets.json
    pub fn new_in(dir: impl AsRef<Path>) -> Self;       // dir/secrets.json（测试 / 隔离）
    pub fn from_file(path: impl Into<PathBuf>) -> Self;
    pub fn path(&self) -> &Path;
    pub fn backend(&self) -> SecretBackend;
    pub fn is_secure(&self) -> bool;
    pub fn set(&self, key: &str, value: &str) -> Result<(), PlatformError>;
    pub fn get(&self, key: &str) -> Result<Option<String>, PlatformError>;
    pub fn delete(&self, key: &str) -> Result<(), PlatformError>;
    pub fn keys(&self) -> Result<Vec<String>, PlatformError>;
}

pub enum SecretBackend { DpapiCurrentUser, PreviewInsecure }
impl SecretBackend {
    pub const fn current() -> Self;
    pub const fn is_secure(self) -> bool;
    pub const fn as_str(self) -> &'static str;
}
pub fn current_secret_backend() -> SecretBackend;
```

语义：

- `get` 键不存在（或文件尚不存在）返回 `Ok(None)`；文件损坏、保护方式不匹配、DPAPI 解密失败返回 `Err`，**不会**伪装成 `None`。
- `delete` 幂等；键不存在、文件不存在都返回 `Ok(())`。`set` 会创建目录与文件。
- `key` 不能为空、全空白或包含控制字符（返回 `InvalidInput`）；`value` 可为任意 UTF-8 字符串（含空串、NUL、多行、Unicode）。
- `get` / `set` / `delete` 只解密/加密涉及的条目，一个坏条目不会阻塞其他键的写入。
- 进程内所有实例共享一把写锁（read-modify-write 不会丢更新）；**跨进程并发写入不在保证范围内**，应用应保持单实例。

磁盘格式（`secrets.json`，版本 1）：

```json
{
  "version": 1,
  "protection": "dpapi-current-user",
  "note": "Encrypted with Windows DPAPI (CurrentUser scope). ...",
  "entries": {
    "ai.api_key": "<base64(DPAPI ciphertext)>"
  }
}
```

- **Windows**：每个值单独 `CryptProtectData`（无熵、无 UI、默认 `CurrentUser` 作用域），密文做标准 base64；读取用 `CryptUnprotectData`。密文换用户/换机器/被篡改时返回 `Crypto` 错误。`protection == "dpapi-current-user"`。
- **非 Windows 预览**：`protection == "preview-insecure-base64-plaintext"`，`note` 写明 `PREVIEW ONLY - NOT SECURE`，`entries` 是**明文 base64**（无加密）。Unix 上新密钥目录为 `0700`、`secrets.json` 为 `0600`（已有目录权限不改；读取时会把已存在文件重新收紧到 `0600`）。**这不是安全存储，UI 必须提示预览模式。**
- 保护方式不匹配（把 Windows DPAPI 文件拿到预览构建，或反之）返回 `ProtectionMismatch`，不会静默清空或覆盖。
- 原子写：同目录 `.{name}.tmp-{pid}-{seq}`（创建即 `0600`）→ `write_all` → `sync_all` → `rename` 覆盖；失败时删除临时文件。损坏/不支持版本的文件在 `get`/`set`/`delete` 时都只报错，不覆盖原文件。
- 明文临时缓冲区（DPAPI 输入副本、预览明文副本、DPAPI 输出明文）做了尽力清零（`write_volatile` + 编译器栅栏）；返回给调用方的 `String` 由调用方负责。不是硬件密钥库，不防御以当前用户身份运行的恶意代码。

### 剪贴板

```rust
pub enum ClipboardData {
    Text(String),
    Image { png: Vec<u8>, width: u32, height: u32 },
}
pub fn read_clipboard() -> Option<ClipboardData>;      // 不可用/为空/不支持 -> None；图片优先于文本
pub fn write_clipboard_text(text: &str) -> Result<(), PlatformError>;
pub fn write_clipboard_image(png: &[u8]) -> Result<(), PlatformError>; // 入参是 PNG 字节
```

- `read_clipboard` 永不 panic；遇到剪贴板被占用时最多重试 3 次（间隔 20ms）。
- 同时存在图片和文本时优先返回 `Image`（浏览器“复制图片”可能同时附带文本/HTML）。
- 文本为空串返回 `None`；图片以 RGBA8 像素为源编码成 PNG，返回 `png` 字节与像素宽高。
- `write_clipboard_image` 先把 PNG 解码成 RGBA8（非法 PNG → `InvalidInput`，不触碰系统剪贴板），再写入。
- 写入操作同样对被占用做最多 3 次重试；失败返回 `Clipboard`。

### 打开路径 / URL / 文件管理器定位

```rust
pub fn open_path(path: impl AsRef<Path>) -> Result<(), PlatformError>;
pub fn open_url(url: &str) -> Result<(), PlatformError>;
pub fn reveal_in_file_manager(path: impl AsRef<Path>) -> Result<(), PlatformError>;
```

- `open_path` / `reveal_in_file_manager`：路径必须存在（否则 `NotFound`，带解析后的绝对路径）；空路径/含 NUL 返回 `InvalidInput`。
- `open_url` 只接受 `http://`、`https://`、`mailto:`（scheme 大小写不敏感；`http(s)` 必须 `://` 且后面非空；`mailto:` 必须有收件人；控制字符拒绝；首尾空白去除）。其他 scheme（`javascript:`、`file:`、`ms-settings:`、`cmd:` 等）返回 `InvalidInput`。需要新协议时请显式扩展白名单。
- Windows：`ShellExecuteW(None, "open", target, null, null, SW_SHOWNORMAL)`；返回值 `<= 32` 视为失败（`OperationFailed`）。定位用 `explorer.exe` + `raw_arg("/select,\"<canonical path>\"")`，去掉 `\\?\` 前缀；`explorer.exe` 可能异步交接给已有 shell 后返回非零，因此只检查 spawn 是否失败。
- macOS：`/usr/bin/open`（定位用 `-R`）；其他 Unix：`xdg-open`（定位时打开父目录）；不经过 shell，路径/URL 作为独立参数传递。命令非零退出返回 `CommandFailed`（含截断的 stderr）。

### 登录时启动

```rust
pub const AUTOSTART_VALUE_NAME: &str = "Luma";
pub const AUTOSTART_BACKGROUND_ARG: &str = "--background";
pub fn launch_at_login(enabled: bool) -> Result<(), PlatformError>;
pub fn launch_at_login_enabled() -> Result<bool, PlatformError>;
```

- Windows：`enabled == true` 时向 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` 的 `Luma` 值写入 `REG_SZ`：
  `"<当前 exe 绝对路径>" --background`；`false` 时删除该值（不存在也算成功）。只动当前用户，不需管理员权限；exe 路径带空格会被双引号包裹。
- 非 Windows 预览：`launch_at_login(_)` 一律返回 `Unsupported`（不注册任何登录项）；`launch_at_login_enabled()` 固定 `Ok(false)`。调用方应将 `Unsupported` 当作“此平台不支持”，在 UI 中置灰或显示预览提示。

### 其他

```rust
pub fn platform_name() -> &'static str; // "windows" / "macos" / "linux"（std::env::consts::OS）
pub fn is_windows_preview() -> bool;    // 非 Windows 宿主上的预览降级 => true
pub fn is_native_windows() -> bool;     // cfg!(windows)
```

## 用法示例

```rust
use luma_platform_windows::{
    ClipboardData, SecretStore, launch_at_login, open_url, read_clipboard, reveal_in_file_manager,
    write_clipboard_text,
};

let secrets = SecretStore::new();
secrets.set("ai.api_key", "sk-...")?;
let key: Option<String> = secrets.get("ai.api_key")?;
secrets.delete("ai.api_key")?;

if let Some(data) = read_clipboard() {
    match data {
        ClipboardData::Text(text) => println!("{text}"),
        ClipboardData::Image { png, width, height } => {
            // png 可直接写入文件或交给图片解码器
            let _ = (png, width, height);
        }
    }
}
write_clipboard_text("要复制的内容")?;
open_url("https://example.com")?;
reveal_in_file_manager("/path/to/file")?;

// 预览构建会返回 Err(PlatformError::Unsupported)，UI 按不支持处理。
if let Err(error) = launch_at_login(true) {
    eprintln!("launch at login unavailable: {error}");
}
```

## 测试与验证

- 单元测试与集成测试都使用临时目录（`SecretStore::new_in`），不会读写真实用户数据目录。
- 不自动触碰真实剪贴板 / 打开外部程序 / 写注册表；这些路径只做纯逻辑测试与签名检查。
- 两个需显式运行的手动冒烟测试：
  - `cargo test -p luma-platform-windows -- --ignored clipboard_roundtrip_smoke`（会覆盖真实系统剪贴板）
  - Windows 真机：`cargo test -p luma-platform-windows -- --ignored launch_at_login_registry_smoke`（会写/删真实 HKCU Run 值并恢复）

本机（macOS）验证结果：

| 命令 | 结果 |
| --- | --- |
| `cargo test -p luma-platform-windows` | 40 单元测试 + 9 集成测试 + 1 文档测试通过；1 个手动剪贴板冒烟测试 ignored |
| `cargo check -p luma-platform-windows` | 通过，无 warning |
| `cargo check -p luma-platform-windows --target x86_64-pc-windows-msvc` | 通过，**仅编译检查（未链接、未运行）** |
| `cargo check -p luma-platform-windows --target x86_64-pc-windows-msvc --tests` | 通过（Windows x64 侧 lib 与测试代码均通过类型检查） |
| `cargo check -p luma-platform-windows --target aarch64-pc-windows-msvc --tests` | 通过（Windows ARM64 侧 lib 与测试代码均通过类型检查） |
| `rustfmt --edition 2024 --check` | 通过 |

## 已知风险与未验证项

- **没有在真实 Windows 11 上运行过任何测试**。以下行为仅通过 `windows` 0.62 API 签名与 `cargo check` 验证，未做运行时/链接验证：
  - DPAPI 实际加解密往返、跨用户/跨机器失败、空字符串与超大值；
  - `ShellExecuteW` 打开文件/URL 的返回值判断与真实启动行为（包括 ARM64）；
  - `explorer.exe /select,"<path>"` 对含空格/非 ASCII/长路径的选中行为（`explorer.exe` 对命令行解析敏感，`raw_arg` 为单参数传递，仍需真机确认）；
  - `HKCU\...\Run` 写入的 `REG_SZ` 数据格式（UTF-16LE + NUL、字节长度）与登录后启动是否携带 `--background`；
  - `arboard` 在 Windows 上的剪贴板图片（DIB/PNG）与文本往返，以及被占用时的重试；
  - 系统 Downloads 已知文件夹在 OneDrive/重定向场景下的解析（由 `dirs` 的 `FOLDERID_Downloads` 提供）。
- **ARM64**：`aarch64-pc-windows-msvc` 的 `cargo check --tests` 已通过（纯编译检查，未链接、未运行）；`windows` crate 与 `arboard` 均为纯 Rust/官方绑定，但 ARM64 真机行为仍需验收。
- **预览降级不安全**：macOS 上的 `SecretStore` 是明文 base64，只有文件权限与 JSON 标记，UI 必须展示预览提示（`is_secure() == false`）。
- **跨进程写入**：`SecretStore` 的锁只在进程内；如果同时启动多个 Luma 进程写同一个 `secrets.json`，仍可能丢更新。应用层应由 `cpui-desktop` 单实例保证。
- **内存清零**是尽力而为：Rust 的 `String`、`serde_json` 解析缓冲、DPAPI 调用栈中的副本无法保证全部清零；本实现只清零自己持有的临时 `Vec<u8>` 与 DPAPI 输出缓冲。
- **未实现的架构能力**（不属于本 crate 当前范围，任务中亦为可选/后续）：剪贴板变化监听（`AddClipboardFormatListener`）、`SendInput` 粘贴、DNS-SD、应用索引/文件搜索、系统通知。`luma-platform-windows` 目前只提供应用外壳直接调用的基础平台适配。
- **clippy**：本机 stable 工具链未安装 clippy 组件，未运行 `cargo clippy`；已用 `rustfmt --check` 与 `cargo check`（零 warning）兜底。

## 文件

| 文件 | 说明 |
| --- | --- |
| `src/lib.rs` | crate 文档、模块导出、`platform_name` / `is_windows_preview` / `is_native_windows` |
| `src/error.rs` | `PlatformError` |
| `src/paths.rs` | 数据/缓存/下载目录与 `ensure_*` |
| `src/secrets.rs` | `SecretStore`、JSON 存储、DPAPI（`#[cfg(windows)]`）与预览降级后端 |
| `src/clipboard.rs` | `ClipboardData`、剪贴板读写、PNG 编解码 |
| `src/open.rs` | `open_path` / `open_url` / `reveal_in_file_manager`、URL 白名单、路径处理 |
| `src/autostart.rs` | `launch_at_login` / `launch_at_login_enabled`（Windows 注册表 / 非 Windows 降级） |
| `src/test_support.rs` | 单测用临时目录 RAII（仅 `cfg(test)`） |
| `tests/public_api.rs` | 从 crate 外部验证公开 API 签名与隔离行为 |
