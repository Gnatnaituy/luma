//! 使用系统默认程序打开路径 / URL，以及在文件管理器中定位文件。
//!
//! * Windows：[`open_path`] / [`open_url`] 走 `ShellExecuteW`（`"open"` 动词，`SW_SHOWNORMAL`），
//!   [`reveal_in_file_manager`] 走 `explorer.exe /select,"<path>"`；不经过 `cmd.exe` 或 shell。
//! * macOS：`/usr/bin/open`（定位用 `-R`）。
//! * 其他 Unix：`xdg-open`（定位时打开父目录）。
//!
//! [`open_url`] 只接受 `http://`、`https://` 与 `mailto:`，避免把任意 scheme（如
//! `javascript:`、`file:`、`ms-settings:`）交给系统 shell 执行。需要其他协议时请显式扩展
//! 白名单，不要绕过校验。
//!
//! 所有调用都不经过 shell 拼接命令；路径/URL 作为独立参数传递。目标不存在时返回
//! [`PlatformError::NotFound`]，不会静默失败。

use std::path::{Path, PathBuf};

#[cfg(any(windows, unix))]
use std::ffi::OsStr;
#[cfg(any(windows, unix))]
use std::process::Command;

use crate::PlatformError;

/// 用系统默认程序打开一个已存在的文件或目录。
///
/// * `path` 不存在 -> [`PlatformError::NotFound`]（包含解析后的绝对路径）；
/// * `path` 为空或含 NUL -> [`PlatformError::InvalidInput`]；
/// * 启动失败 -> [`PlatformError::OperationFailed`] / [`PlatformError::CommandFailed`]。
///
/// 不会等待 GUI 程序退出。
pub fn open_path(path: impl AsRef<Path>) -> Result<(), PlatformError> {
    let path = existing_absolute(path.as_ref())?;
    open_path_native(&path)
}

/// 用系统默认浏览器/邮件客户端打开 URL。
///
/// 仅允许 `http`、`https`、`mailto` scheme（大小写不敏感）；`http(s)` 必须写成
/// `scheme://...` 形式，`mailto:` 后必须有收件人。其他 scheme、空串或包含控制字符的 URL
/// 返回 [`PlatformError::InvalidInput`]。URL 首尾空白会被去掉。
pub fn open_url(url: &str) -> Result<(), PlatformError> {
    let url = validate_external_url(url)?;
    open_url_native(url)
}

/// 在系统文件管理器中显示并选中 `path`（文件或目录，必须已存在）。
///
/// * Windows：`explorer.exe /select,"<canonical path>"`；
/// * macOS：`open -R <path>`（在 Finder 中选中）；
/// * 其他 Unix：`xdg-open <parent dir>`（打开所在目录）。
///
/// 路径不存在返回 [`PlatformError::NotFound`]；空路径/含 NUL 返回
/// [`PlatformError::InvalidInput`]。
pub fn reveal_in_file_manager(path: impl AsRef<Path>) -> Result<(), PlatformError> {
    let path = existing_absolute(path.as_ref())?;
    reveal_native(&path)
}

/// 校验路径非空、不含 NUL 且确实存在，并转换为绝对路径（不解析符号链接）。
fn existing_absolute(path: &Path) -> Result<PathBuf, PlatformError> {
    if path.as_os_str().is_empty() {
        return Err(PlatformError::InvalidInput(
            "path must not be empty".to_owned(),
        ));
    }
    if path.as_os_str().as_encoded_bytes().contains(&0) {
        return Err(PlatformError::InvalidInput(
            "path must not contain a NUL character".to_owned(),
        ));
    }
    let absolute = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()?.join(path)
    };
    if !absolute.exists() {
        return Err(PlatformError::NotFound(absolute));
    }
    Ok(absolute)
}

/// 校验外部 URL：只允许 `http://`、`https://`、`mailto:`。
fn validate_external_url(url: &str) -> Result<&str, PlatformError> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return Err(PlatformError::InvalidInput(
            "URL must not be empty".to_owned(),
        ));
    }
    if trimmed.chars().any(char::is_control) {
        return Err(PlatformError::InvalidInput(
            "URL must not contain control characters".to_owned(),
        ));
    }
    let Some((scheme, rest)) = trimmed.split_once(':') else {
        return Err(PlatformError::InvalidInput(
            "URL must start with http://, https://, or mailto:".to_owned(),
        ));
    };
    let scheme_lower = scheme.to_ascii_lowercase();
    match scheme_lower.as_str() {
        "http" | "https" => {
            if rest.len() <= 2 || !rest.starts_with("//") {
                return Err(PlatformError::InvalidInput(format!(
                    "`{scheme_lower}` URL must have the form `{scheme_lower}://host/...`"
                )));
            }
        }
        "mailto" => {
            if rest.trim().is_empty() {
                return Err(PlatformError::InvalidInput(
                    "mailto URL must include a recipient".to_owned(),
                ));
            }
        }
        _ => {
            return Err(PlatformError::InvalidInput(format!(
                "unsupported URL scheme `{scheme}`; only http, https and mailto are allowed"
            )));
        }
    }
    Ok(trimmed)
}

// ---------------------------------------------------------------------------
// Windows native implementation (ShellExecuteW / explorer.exe)
// ---------------------------------------------------------------------------

/// Windows：调用 `ShellExecuteW` 用系统默认程序打开目标。
#[cfg(windows)]
fn open_target(target: &OsStr, verb: &str) -> Result<(), PlatformError> {
    use std::os::windows::ffi::OsStrExt;
    use windows::Win32::UI::Shell::ShellExecuteW;
    use windows::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    use windows::core::PCWSTR;

    let mut target_wide: Vec<u16> = target.encode_wide().collect();
    if target_wide.contains(&0) {
        return Err(PlatformError::InvalidInput(
            "target must not contain a NUL character".to_owned(),
        ));
    }
    target_wide.push(0);
    let mut verb_wide: Vec<u16> = verb.encode_utf16().collect();
    verb_wide.push(0);

    // SAFETY: both wide strings are NUL-terminated and outlive the call; ShellExecuteW
    // only reads them. The optional parameters are null pointers, and `SW_SHOWNORMAL`
    // requests a normally shown window. A return value <= 32 is a ShellExecute error code
    // (not a real HINSTANCE).
    let result = unsafe {
        ShellExecuteW(
            None,
            PCWSTR(verb_wide.as_ptr()),
            PCWSTR(target_wide.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        )
    };
    let code = result.0 as isize;
    if code <= 32 {
        return Err(PlatformError::OperationFailed(format!(
            "ShellExecuteW failed to {verb} target (error code {code})"
        )));
    }
    Ok(())
}

#[cfg(windows)]
fn open_path_native(path: &Path) -> Result<(), PlatformError> {
    open_target(path.as_os_str(), "open")
}

#[cfg(windows)]
fn open_url_native(url: &str) -> Result<(), PlatformError> {
    open_target(OsStr::new(url), "open")
}

#[cfg(windows)]
fn reveal_native(path: &Path) -> Result<(), PlatformError> {
    use std::ffi::OsString;
    use std::os::windows::ffi::{OsStrExt, OsStringExt};
    use std::os::windows::process::CommandExt;

    let canonical = match std::fs::canonicalize(path) {
        Ok(canonical) => canonical,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Err(PlatformError::NotFound(path.to_path_buf()));
        }
        Err(error) => return Err(error.into()),
    };
    let target = strip_verbatim_prefix(&canonical);

    // explorer.exe has its own command-line parsing; pass `/select,"<path>"` as one raw
    // argument so paths with spaces are selected correctly.
    let mut argument: Vec<u16> = "/select,\"".encode_utf16().collect();
    argument.extend(target.as_os_str().encode_wide());
    argument.push(u16::from(b'"'));
    let argument = OsString::from_wide(&argument);

    // explorer.exe may hand off to the already-running shell and exit with a non-zero
    // code even on success, so only spawn failures are reported.
    Command::new("explorer.exe")
        .raw_arg(argument)
        .spawn()
        .map(|_| ())
        .map_err(|error| {
            PlatformError::OperationFailed(format!("failed to launch explorer.exe: {error}"))
        })
}

/// 去掉 `canonicalize` 在 Windows 上加的 `\\?\` 前缀，并把 `\\?\UNC\server\share`
/// 还原为 `\\server\share`，因为 `explorer.exe` 对 verbatim 路径支持不佳。
#[cfg(windows)]
pub(crate) fn strip_verbatim_prefix(path: &Path) -> PathBuf {
    use std::ffi::OsString;
    use std::os::windows::ffi::{OsStrExt, OsStringExt};

    let wide: Vec<u16> = path.as_os_str().encode_wide().collect();
    const PREFIX: [u16; 4] = [b'\\' as u16, b'\\' as u16, b'?' as u16, b'\\' as u16];
    if !wide.starts_with(&PREFIX) {
        return path.to_path_buf();
    }
    let rest = &wide[PREFIX.len()..];
    const UNC_PREFIX: [u16; 4] = [b'U' as u16, b'N' as u16, b'C' as u16, b'\\' as u16];
    if rest.starts_with(&UNC_PREFIX) {
        let mut converted: Vec<u16> = vec![b'\\' as u16, b'\\' as u16];
        converted.extend_from_slice(&rest[UNC_PREFIX.len()..]);
        return PathBuf::from(OsString::from_wide(&converted));
    }
    PathBuf::from(OsString::from_wide(rest))
}

// ---------------------------------------------------------------------------
// macOS / Unix implementation (open / xdg-open, never via a shell)
// ---------------------------------------------------------------------------

#[cfg(unix)]
fn run_command(program: &str, args: &[&OsStr]) -> Result<(), PlatformError> {
    let output = Command::new(program)
        .args(args.iter().copied())
        .output()
        .map_err(|error| {
            PlatformError::OperationFailed(format!("failed to run {program}: {error}"))
        })?;
    if output.status.success() {
        return Ok(());
    }
    let stderr: String = String::from_utf8_lossy(&output.stderr)
        .trim()
        .chars()
        .take(400)
        .collect();
    Err(PlatformError::CommandFailed {
        program: program.to_owned(),
        code: output.status.code(),
        stderr,
    })
}

#[cfg(target_os = "macos")]
fn open_path_native(path: &Path) -> Result<(), PlatformError> {
    run_command("/usr/bin/open", &[path.as_os_str()])
}

#[cfg(target_os = "macos")]
fn open_url_native(url: &str) -> Result<(), PlatformError> {
    run_command("/usr/bin/open", &[OsStr::new(url)])
}

#[cfg(target_os = "macos")]
fn reveal_native(path: &Path) -> Result<(), PlatformError> {
    run_command("/usr/bin/open", &[OsStr::new("-R"), path.as_os_str()])
}

#[cfg(all(unix, not(target_os = "macos")))]
fn open_path_native(path: &Path) -> Result<(), PlatformError> {
    run_command("xdg-open", &[path.as_os_str()])
}

#[cfg(all(unix, not(target_os = "macos")))]
fn open_url_native(url: &str) -> Result<(), PlatformError> {
    run_command("xdg-open", &[OsStr::new(url)])
}

#[cfg(all(unix, not(target_os = "macos")))]
fn reveal_native(path: &Path) -> Result<(), PlatformError> {
    let parent = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    run_command("xdg-open", &[parent.as_os_str()])
}

#[cfg(not(any(windows, unix)))]
fn open_path_native(_path: &Path) -> Result<(), PlatformError> {
    Err(PlatformError::Unsupported(
        "open_path is not implemented on this platform".to_owned(),
    ))
}

#[cfg(not(any(windows, unix)))]
fn open_url_native(_url: &str) -> Result<(), PlatformError> {
    Err(PlatformError::Unsupported(
        "open_url is not implemented on this platform".to_owned(),
    ))
}

#[cfg(not(any(windows, unix)))]
fn reveal_native(_path: &Path) -> Result<(), PlatformError> {
    Err(PlatformError::Unsupported(
        "reveal_in_file_manager is not implemented on this platform".to_owned(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_http_https_and_mailto_urls() {
        for url in [
            "https://example.com",
            "https://example.com/path?q=1#frag",
            "http://localhost:47821/v2/sync",
            "HTTP://EXAMPLE.COM/upper",
            "mailto:user@example.com",
            "mailto:user@example.com?subject=Hello",
            "  https://example.com/trimmed  ",
        ] {
            let validated =
                validate_external_url(url).unwrap_or_else(|error| panic!("{url}: {error}"));
            assert_eq!(validated, url.trim());
        }
    }

    #[test]
    fn rejects_dangerous_or_malformed_urls() {
        for url in [
            "",
            "   ",
            "example.com",
            "javascript:alert(1)",
            "JAVASCRIPT:alert(1)",
            "file:///etc/passwd",
            "file://C:/Windows/System32/calc.exe",
            "data:text/html,<script>alert(1)</script>",
            "ms-settings:privacy",
            "vbscript:msgbox(1)",
            "cmd:/c calc",
            "https://",
            "http://",
            "https:example.com",
            "http:example.com",
            "https://exa\nmple.com",
            "https://example.com/\0evil",
            "mailto:",
            "mailto:   ",
            "://missing-scheme",
        ] {
            let error =
                validate_external_url(url).expect_err(&format!("url {url:?} must be rejected"));
            assert!(
                matches!(error, PlatformError::InvalidInput(_)),
                "url {url:?} produced unexpected error: {error}"
            );
        }
    }

    #[test]
    fn open_url_rejects_before_spawning_anything() {
        for url in [
            "javascript:alert(1)",
            "file:///etc/passwd",
            "cmd:/c calc",
            "",
        ] {
            let error = open_url(url).expect_err("unsafe URL must be rejected");
            assert!(
                matches!(error, PlatformError::InvalidInput(_)),
                "got {error}"
            );
        }
    }

    #[test]
    fn open_path_rejects_missing_empty_and_nul_paths() {
        let temp = crate::test_support::TempDir::new("open-missing");
        let missing = temp.path().join("does-not-exist.txt");
        match open_path(&missing) {
            Err(PlatformError::NotFound(path)) => assert_eq!(path, missing),
            other => panic!("expected NotFound, got {other:?}"),
        }

        assert!(matches!(open_path(""), Err(PlatformError::InvalidInput(_))));
        assert!(matches!(
            open_path(Path::new("bad\0path")),
            Err(PlatformError::InvalidInput(_))
        ));
    }

    #[test]
    fn reveal_rejects_missing_empty_and_nul_paths() {
        let temp = crate::test_support::TempDir::new("reveal-missing");
        let missing = temp.path().join("nope").join("also-nope.txt");
        match reveal_in_file_manager(&missing) {
            Err(PlatformError::NotFound(path)) => assert_eq!(path, missing),
            other => panic!("expected NotFound, got {other:?}"),
        }
        assert!(matches!(
            reveal_in_file_manager(""),
            Err(PlatformError::InvalidInput(_))
        ));
        assert!(matches!(
            reveal_in_file_manager(Path::new("bad\0path")),
            Err(PlatformError::InvalidInput(_))
        ));
    }

    #[test]
    fn existing_absolute_resolves_and_checks_existence() {
        let temp = crate::test_support::TempDir::new("open-abs");
        let file = temp.path().join("file.txt");
        std::fs::write(&file, b"hello").unwrap();

        let resolved = existing_absolute(&file).expect("existing file resolves");
        assert!(resolved.is_absolute());
        assert!(resolved.ends_with("file.txt"));

        // Relative paths are resolved against the current directory (without changing cwd,
        // which would race with other tests): construct a relative path to a file that
        // exists next to cwd only if possible is environment-dependent, so just check that
        // the missing-path error carries an absolute path.
        match existing_absolute(Path::new("luma-definitely-missing-relative-path")) {
            Err(PlatformError::NotFound(path)) => assert!(path.is_absolute()),
            other => panic!("expected NotFound with absolute path, got {other:?}"),
        }
    }

    #[cfg(windows)]
    #[test]
    fn windows_helper_strips_verbatim_prefix() {
        assert_eq!(
            strip_verbatim_prefix(Path::new(r"\\?\C:\Users\Luma\file.txt")),
            PathBuf::from(r"C:\Users\Luma\file.txt")
        );
        assert_eq!(
            strip_verbatim_prefix(Path::new(r"\\?\UNC\server\share\file.txt")),
            PathBuf::from(r"\\server\share\file.txt")
        );
        assert_eq!(
            strip_verbatim_prefix(Path::new(r"C:\already\normal.txt")),
            PathBuf::from(r"C:\already\normal.txt")
        );
    }
}
