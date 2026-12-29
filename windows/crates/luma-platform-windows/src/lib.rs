//! Luma 的 Windows 平台适配层。
//!
//! 这个 crate 同时服务两个场景：
//!
//! * **Windows 原生**（`cfg(windows)`）：DPAPI（CurrentUser）保护密钥，
//!   `ShellExecuteW` / `explorer.exe` 打开路径与 URL，`arboard` 读写剪贴板，
//!   路径来自 `%LOCALAPPDATA%` 与系统 Downloads 已知文件夹。
//! * **非 Windows 预览降级**（例如 macOS 开发机）：保留完全相同的公开 API，
//!   但密钥只做**明文 base64** 落盘（[`SecretBackend::PreviewInsecure`]，
//!   明确**不安全**），路径使用各平台常规目录。用于 UI 预览与核心逻辑联调。
//!
//! 本 crate 不依赖 CPUI、Tokio 或 `luma-core`，可以被普通测试进程直接调用；
//! 也不依赖 `luma-sync`，避免循环依赖。
//!
//! # 快速上手
//!
//! ```
//! use luma_platform_windows::{
//!     cache_dir, data_dir, downloads_dir, open_path, open_url, read_clipboard,
//!     reveal_in_file_manager, write_clipboard_text, ClipboardData, SecretStore,
//! };
//!
//! // 路径函数只返回路径，不创建目录；需要时调用 ensure_*。
//! let _data = data_dir();
//! let _cache = cache_dir();
//! let _downloads = downloads_dir();
//!
//! // 密钥：默认落在 data_dir()/secrets.json；测试请用 new_in(temp_dir)。
//! # let tmp = std::env::temp_dir().join(format!("luma-doctest-{}", std::process::id()));
//! # std::fs::create_dir_all(&tmp).unwrap();
//! let store = SecretStore::new_in(&tmp);
//! store.set("ai.api_key", "sk-example").unwrap();
//! assert_eq!(store.get("ai.api_key").unwrap().as_deref(), Some("sk-example"));
//! store.delete("ai.api_key").unwrap();
//! assert_eq!(store.get("ai.api_key").unwrap(), None);
//! # let _ = std::fs::remove_dir_all(&tmp);
//!
//! // 剪贴板：读取可能为空或不可用，返回 Option；写入返回 Result。
//! if let Some(ClipboardData::Text(text)) = read_clipboard() {
//!     let _ = text;
//! }
//! let _ = write_clipboard_text("hello");
//!
//! // 打开外部目标（仅允许 http/https/mailto）。这些调用会真正启动系统程序，
//! // 文档测试里只引用函数以确认签名，不实际执行。
//! use luma_platform_windows::PlatformError;
//! let _: fn(&str) -> Result<(), PlatformError> = open_url;
//! let _: fn(std::path::PathBuf) -> Result<(), PlatformError> = open_path;
//! let _: fn(std::path::PathBuf) -> Result<(), PlatformError> = reveal_in_file_manager;
//! ```
//!
//! # 平台矩阵
//!
//! | 能力 | Windows 原生 | macOS / 其他（预览降级） |
//! | --- | --- | --- |
//! | 密钥保护 | DPAPI `CurrentUser` + base64 密文 JSON | 明文 base64 + `protection` 标记，**不安全** |
//! | 剪贴板 | `arboard`（系统剪贴板） | `arboard`（系统剪贴板） |
//! | 打开路径 / URL | `ShellExecuteW` | `open`（macOS）/ `xdg-open` |
//! | 文件管理器定位 | `explorer.exe /select,<path>` | `open -R`（macOS）/ 打开父目录 |
//! | 数据目录 | `%LOCALAPPDATA%\Luma` | macOS：`~/Library/Application Support/Luma` |
//! | 缓存目录 | `%LOCALAPPDATA%\Luma\cache` | macOS：`~/Library/Caches/Luma` |
//! | 下载目录 | 系统 Downloads 已知文件夹下的 `Luma` | `~/Downloads/Luma` |
//! | 登录时启动 | `HKCU\...\Run` 的 `Luma` 值：`"<exe>" --background` | 不支持，返回 `Unsupported` |

#![forbid(unsafe_op_in_unsafe_fn)]
#![warn(missing_debug_implementations)]

mod autostart;
mod clipboard;
mod error;
mod open;
mod paths;
mod secrets;
#[cfg(test)]
mod test_support;

pub use autostart::{
    AUTOSTART_BACKGROUND_ARG, AUTOSTART_VALUE_NAME, launch_at_login, launch_at_login_enabled,
};
pub use clipboard::{ClipboardData, read_clipboard, write_clipboard_image, write_clipboard_text};
pub use error::PlatformError;
pub use open::{open_path, open_url, reveal_in_file_manager};
pub use paths::{
    APP_DIR_NAME, cache_dir, data_dir, downloads_dir, ensure_cache_dir, ensure_data_dir,
    ensure_dir, ensure_downloads_dir,
};
pub use secrets::{SecretBackend, SecretStore, current_secret_backend};

/// 当前编译目标的平台标识，与同步协议中的 `platform` 取值一致：
/// Windows 为 `"windows"`，macOS 为 `"macos"`，Linux 为 `"linux"`。
pub fn platform_name() -> &'static str {
    std::env::consts::OS
}

/// 是否运行在**非 Windows 宿主**上的“Windows 客户端预览降级模式”。
///
/// 预览模式下密钥存储不安全（见 [`SecretBackend::PreviewInsecure`]），
/// UI 应显示明确提示；在真实 Windows 上返回 `false`。
pub fn is_windows_preview() -> bool {
    !cfg!(windows)
}

/// 是否运行在原生 Windows 实现上（`cfg(windows)`）。
pub fn is_native_windows() -> bool {
    cfg!(windows)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn platform_helpers_are_consistent() {
        assert_eq!(platform_name(), std::env::consts::OS);
        assert_eq!(is_native_windows(), cfg!(windows));
        assert_eq!(is_windows_preview(), !cfg!(windows));
        assert_ne!(is_native_windows(), is_windows_preview());
    }

    #[test]
    fn secret_backend_matches_platform() {
        #[cfg(windows)]
        {
            assert_eq!(current_secret_backend(), SecretBackend::DpapiCurrentUser);
            assert!(current_secret_backend().is_secure());
            assert_eq!(
                SecretBackend::DpapiCurrentUser.as_str(),
                "dpapi-current-user"
            );
        }
        #[cfg(not(windows))]
        {
            assert_eq!(current_secret_backend(), SecretBackend::PreviewInsecure);
            assert!(!current_secret_backend().is_secure());
            assert_eq!(
                SecretBackend::PreviewInsecure.as_str(),
                "preview-insecure-base64-plaintext"
            );
        }
    }
}
