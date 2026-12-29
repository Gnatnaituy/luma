//! 应用目录解析。
//!
//! 所有函数只计算路径，**不会创建目录**，也不会触碰磁盘。需要确保目录存在时调用
//! [`ensure_data_dir`]、[`ensure_cache_dir`]、[`ensure_downloads_dir`] 或 [`ensure_dir`]。
//!
//! 目录约定：
//!
//! * Windows：数据 `%LOCALAPPDATA%\Luma`；缓存 `%LOCALAPPDATA%\Luma\cache`；
//!   接收文件 `%Downloads%\Luma`（Downloads 来自系统已知文件夹，支持 OneDrive/重定向）。
//! * macOS（预览）：数据 `~/Library/Application Support/Luma`；缓存 `~/Library/Caches/Luma`；
//!   接收文件 `~/Downloads/Luma`。
//! * 其他 Unix：`$XDG_DATA_HOME/Luma`（默认 `~/.local/share/Luma`）、
//!   `$XDG_CACHE_HOME/Luma`（默认 `~/.cache/Luma`）、`~/Downloads/Luma`。

use std::path::{Path, PathBuf};

use crate::PlatformError;

/// 应用目录名：`Luma`。
pub const APP_DIR_NAME: &str = "Luma";

/// 数据目录：配置、同步数据集、密钥文件等长期数据。
///
/// * Windows：`%LOCALAPPDATA%\Luma`（`LOCALAPPDATA` 缺失时才回退到已知文件夹 API / 用户目录）。
/// * macOS：`~/Library/Application Support/Luma`。
/// * 其他 Unix：`$XDG_DATA_HOME/Luma` 或 `~/.local/share/Luma`。
///
/// 不创建目录。
#[cfg(windows)]
pub fn data_dir() -> PathBuf {
    if let Some(local_app_data) = env_absolute_dir("LOCALAPPDATA") {
        return local_app_data.join(APP_DIR_NAME);
    }
    if let Some(local_app_data) = dirs::data_local_dir() {
        return local_app_data.join(APP_DIR_NAME);
    }
    if let Some(home) = dirs::home_dir() {
        return home.join("AppData").join("Local").join(APP_DIR_NAME);
    }
    fallback_root().join("data").join(APP_DIR_NAME)
}

/// 数据目录：`~/Library/Application Support/Luma`。
///
/// 不创建目录。
#[cfg(target_os = "macos")]
pub fn data_dir() -> PathBuf {
    if let Some(dir) = dirs::data_dir() {
        return dir.join(APP_DIR_NAME);
    }
    if let Some(home) = dirs::home_dir() {
        return home
            .join("Library")
            .join("Application Support")
            .join(APP_DIR_NAME);
    }
    fallback_root().join("data").join(APP_DIR_NAME)
}

/// 数据目录：`$XDG_DATA_HOME/Luma` 或 `~/.local/share/Luma`。
///
/// 不创建目录。
#[cfg(all(unix, not(target_os = "macos")))]
pub fn data_dir() -> PathBuf {
    if let Some(dir) = dirs::data_dir() {
        return dir.join(APP_DIR_NAME);
    }
    if let Some(home) = dirs::home_dir() {
        return home.join(".local").join("share").join(APP_DIR_NAME);
    }
    fallback_root().join("data").join(APP_DIR_NAME)
}

/// 数据目录（未知平台的兜底：临时目录下的 `luma/data/Luma`）。
///
/// 不创建目录。
#[cfg(not(any(windows, unix)))]
pub fn data_dir() -> PathBuf {
    fallback_root().join("data").join(APP_DIR_NAME)
}

/// 缓存目录：可随时清理的行情、天气、缩略图等缓存。
///
/// * Windows：`%LOCALAPPDATA%\Luma\cache`（与 [`data_dir`] 同级，便于一起清理）。
/// * macOS：`~/Library/Caches/Luma`。
/// * 其他 Unix：`$XDG_CACHE_HOME/Luma` 或 `~/.cache/Luma`。
///
/// 不创建目录。
#[cfg(windows)]
pub fn cache_dir() -> PathBuf {
    data_dir().join("cache")
}

/// 缓存目录：`~/Library/Caches/Luma`。
///
/// 不创建目录。
#[cfg(target_os = "macos")]
pub fn cache_dir() -> PathBuf {
    if let Some(dir) = dirs::cache_dir() {
        return dir.join(APP_DIR_NAME);
    }
    if let Some(home) = dirs::home_dir() {
        return home.join("Library").join("Caches").join(APP_DIR_NAME);
    }
    fallback_root().join("cache").join(APP_DIR_NAME)
}

/// 缓存目录：`$XDG_CACHE_HOME/Luma` 或 `~/.cache/Luma`。
///
/// 不创建目录。
#[cfg(all(unix, not(target_os = "macos")))]
pub fn cache_dir() -> PathBuf {
    if let Some(dir) = dirs::cache_dir() {
        return dir.join(APP_DIR_NAME);
    }
    if let Some(home) = dirs::home_dir() {
        return home.join(".cache").join(APP_DIR_NAME);
    }
    fallback_root().join("cache").join(APP_DIR_NAME)
}

/// 缓存目录（未知平台的兜底：临时目录下的 `luma/cache/Luma`）。
///
/// 不创建目录。
#[cfg(not(any(windows, unix)))]
pub fn cache_dir() -> PathBuf {
    fallback_root().join("cache").join(APP_DIR_NAME)
}

/// 接收文件 / 导出文件目录：系统 Downloads 下的 `Luma` 子目录。
///
/// * Windows：系统 Downloads **已知文件夹**（`FOLDERID_Downloads`，因此会跟随
///   OneDrive / 用户重定向），缺失时回退到 `%USERPROFILE%\Downloads`，再不行回退到临时目录。
/// * macOS：`~/Downloads/Luma`（若系统下载目录无法解析，也回退到 `~/Downloads`）。
/// * 其他 Unix：`dirs::download_dir()` 下的 `Luma`，回退到 `~/Downloads/Luma`。
///
/// 不创建目录。
pub fn downloads_dir() -> PathBuf {
    let base = dirs::download_dir()
        .or_else(|| dirs::home_dir().map(|home| home.join("Downloads")))
        .unwrap_or_else(|| fallback_root().join("Downloads"));
    base.join(APP_DIR_NAME)
}

/// 递归创建目录（已存在视为成功，不改变已有目录权限）。
pub fn ensure_dir(path: impl AsRef<Path>) -> Result<(), PlatformError> {
    std::fs::create_dir_all(path.as_ref())?;
    Ok(())
}

/// 确保 [`data_dir`] 存在并返回它。
pub fn ensure_data_dir() -> Result<PathBuf, PlatformError> {
    let dir = data_dir();
    ensure_dir(&dir)?;
    Ok(dir)
}

/// 确保 [`cache_dir`] 存在并返回它。
pub fn ensure_cache_dir() -> Result<PathBuf, PlatformError> {
    let dir = cache_dir();
    ensure_dir(&dir)?;
    Ok(dir)
}

/// 确保 [`downloads_dir`] 存在并返回它。
pub fn ensure_downloads_dir() -> Result<PathBuf, PlatformError> {
    let dir = downloads_dir();
    ensure_dir(&dir)?;
    Ok(dir)
}

/// 读取非空且为绝对路径的环境变量目录；无效时返回 `None`。
#[cfg(windows)]
fn env_absolute_dir(name: &str) -> Option<PathBuf> {
    let value = std::env::var_os(name)?;
    if value.is_empty() {
        return None;
    }
    let path = PathBuf::from(value);
    path.is_absolute().then_some(path)
}

/// 所有已知位置都解析失败时的最后兜底（正常系统上不会走到这里）。
fn fallback_root() -> PathBuf {
    std::env::temp_dir().join("luma")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dirs_end_with_app_name() {
        assert_eq!(data_dir().file_name(), Some(std::ffi::OsStr::new("Luma")));
        assert_eq!(cache_dir().file_name(), Some(std::ffi::OsStr::new("Luma")));
        assert_eq!(
            downloads_dir().file_name(),
            Some(std::ffi::OsStr::new("Luma"))
        );
        assert!(data_dir().is_absolute(), "data_dir should be absolute");
        assert!(cache_dir().is_absolute(), "cache_dir should be absolute");
        assert!(
            downloads_dir().is_absolute(),
            "downloads_dir should be absolute"
        );
    }

    #[cfg(windows)]
    #[test]
    fn windows_paths_match_platform_conventions() {
        if let Some(local) = std::env::var_os("LOCALAPPDATA").filter(|v| !v.is_empty()) {
            assert_eq!(data_dir(), PathBuf::from(local).join("Luma"));
        }
        assert_eq!(cache_dir(), data_dir().join("cache"));
        if let Some(downloads) = dirs::download_dir() {
            assert_eq!(downloads_dir(), downloads.join("Luma"));
        }
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn macos_paths_match_platform_conventions() {
        assert_eq!(data_dir(), dirs::data_dir().unwrap().join("Luma"));
        assert_eq!(cache_dir(), dirs::cache_dir().unwrap().join("Luma"));
        assert_eq!(downloads_dir(), dirs::download_dir().unwrap().join("Luma"));
        assert!(data_dir().ends_with("Application Support/Luma"));
        assert!(cache_dir().ends_with("Library/Caches/Luma"));
        assert!(downloads_dir().ends_with("Downloads/Luma"));
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    #[test]
    fn unix_paths_match_platform_conventions() {
        assert_eq!(data_dir(), dirs::data_dir().unwrap().join("Luma"));
        assert_eq!(cache_dir(), dirs::cache_dir().unwrap().join("Luma"));
        if let Some(downloads) = dirs::download_dir() {
            assert_eq!(downloads_dir(), downloads.join("Luma"));
        }
    }

    #[test]
    fn data_and_cache_dirs_are_distinct() {
        assert_ne!(data_dir(), cache_dir());
        assert_ne!(data_dir(), downloads_dir());
    }

    #[test]
    fn ensure_dir_creates_nested_directories() {
        let temp = crate::test_support::TempDir::new("paths");
        let nested = temp.path().join("a").join("b").join("c");
        assert!(!nested.exists());
        ensure_dir(&nested).expect("create nested dirs");
        assert!(nested.is_dir());
        // Idempotent on an existing directory.
        ensure_dir(&nested).expect("ensure existing dir");
        assert!(nested.is_dir());
    }

    #[test]
    fn ensure_dir_surfaces_io_errors_instead_of_panicking() {
        let temp = crate::test_support::TempDir::new("paths-err");
        let file = temp.path().join("not-a-dir");
        std::fs::write(&file, b"x").unwrap();
        let error = ensure_dir(file.join("child")).expect_err("file blocks directory creation");
        assert!(matches!(error, PlatformError::Io(_)), "unexpected: {error}");
    }
}
