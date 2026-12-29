//! 登录时自启动（仅 Windows 当前用户）。
//!
//! Windows 实现只读写 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` 下名为 `Luma`
//! 的 `REG_SZ` 值，内容为 `"<当前 exe 绝对路径>" --background`。只影响当前用户，不需要管理员
//! 权限，也不写 `HKLM` 或创建计划任务/服务。
//!
//! 非 Windows 预览构建没有安装登录项：`launch_at_login` 返回
//! [`PlatformError::Unsupported`]，[`launch_at_login_enabled`] 固定返回 `Ok(false)`。

#[cfg(any(windows, test))]
use std::path::Path;

use crate::PlatformError;

/// Run 键下使用的值名。
pub const AUTOSTART_VALUE_NAME: &str = "Luma";

/// 登录时启动传给 exe 的参数。
pub const AUTOSTART_BACKGROUND_ARG: &str = "--background";

/// 设置或取消当前用户的“登录时启动”。
///
/// * **Windows**：`enabled == true` 时写入 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
///   的 `Luma` 值（`"<当前 exe>" --background`）；`enabled == false` 时删除该值（不存在也算成功）。
///   失败（无权限、注册表不可写等）返回 [`PlatformError::OperationFailed`]。
/// * **非 Windows（预览降级）**：不会注册任何登录项，返回 [`PlatformError::Unsupported`]。
///   调用方应把该错误当作“此平台不支持”，在 UI 中置灰该选项或显示预览提示，不要把
///   它当成致命错误。
pub fn launch_at_login(enabled: bool) -> Result<(), PlatformError> {
    #[cfg(windows)]
    {
        if enabled {
            enable_autostart()
        } else {
            disable_autostart()
        }
    }
    #[cfg(not(windows))]
    {
        let _ = enabled;
        Err(PlatformError::Unsupported(format!(
            "launch_at_login is only supported on native Windows; the preview build on {} does not register a login item",
            crate::platform_name()
        )))
    }
}

/// 查询当前用户是否已注册 Luma 的登录启动项。
///
/// * **Windows**：Run 键中存在非空的 `Luma` `REG_SZ` 值（不校验它是否仍指向当前 exe）。
///   键或值不存在返回 `Ok(false)`；读取失败返回 [`PlatformError::OperationFailed`]。
/// * **非 Windows（预览降级）**：没有注册登录项，固定返回 `Ok(false)`。
pub fn launch_at_login_enabled() -> Result<bool, PlatformError> {
    #[cfg(windows)]
    {
        query_autostart()
    }
    #[cfg(not(windows))]
    {
        Ok(false)
    }
}

/// 生成写入 Run 键的命令行：`"<exe 路径>" --background`。
///
/// exe 路径必须能表示为 UTF-8 且不含双引号（Windows 文件名本身不允许 `"`）。
#[cfg(any(windows, test))]
fn autostart_command_line(exe: &Path) -> Result<String, PlatformError> {
    let exe = exe.to_str().ok_or_else(|| {
        PlatformError::OperationFailed(
            "current executable path is not valid Unicode; cannot register launch-at-login"
                .to_owned(),
        )
    })?;
    if exe.is_empty() {
        return Err(PlatformError::OperationFailed(
            "current executable path is empty; cannot register launch-at-login".to_owned(),
        ));
    }
    if exe.contains('"') {
        return Err(PlatformError::OperationFailed(
            "current executable path contains a double quote; cannot register launch-at-login"
                .to_owned(),
        ));
    }
    Ok(format!("\"{exe}\" {AUTOSTART_BACKGROUND_ARG}"))
}

#[cfg(windows)]
const RUN_SUBKEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";

/// 把字符串编码为以 NUL 结尾的 UTF-16。
#[cfg(windows)]
fn wide_null(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(windows)]
fn enable_autostart() -> Result<(), PlatformError> {
    use windows::Win32::Foundation::ERROR_SUCCESS;
    use windows::Win32::System::Registry::{
        HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, REG_SZ, RegCloseKey, RegOpenKeyExW, RegSetValueExW,
    };
    use windows::core::PCWSTR;

    let exe = std::env::current_exe().map_err(|error| {
        PlatformError::OperationFailed(format!(
            "failed to resolve current executable path for launch-at-login: {error}"
        ))
    })?;
    let exe = crate::open::strip_verbatim_prefix(&exe);
    let command_line = autostart_command_line(&exe)?;
    // REG_SZ data: UTF-16 code units, including the terminating NUL, in little-endian bytes.
    let command_wide = wide_null(&command_line);
    let command_bytes: Vec<u8> = command_wide
        .iter()
        .flat_map(|unit| unit.to_le_bytes())
        .collect();
    let subkey = wide_null(RUN_SUBKEY);
    let value_name = wide_null(AUTOSTART_VALUE_NAME);

    let mut key = HKEY::default();
    // SAFETY: `subkey` is a NUL-terminated wide string, `key` is a valid out-pointer, and
    // the access mask only requests writing values under the current user's Run key.
    let status = unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(subkey.as_ptr()),
            None,
            KEY_SET_VALUE,
            &mut key,
        )
    };
    if status != ERROR_SUCCESS {
        return Err(PlatformError::OperationFailed(format!(
            "failed to open HKCU\\{RUN_SUBKEY} for launch-at-login (Windows error {})",
            status.0
        )));
    }

    // SAFETY: `key` was opened successfully; `value_name` is NUL-terminated; `command_bytes`
    // holds an even-length UTF-16LE string ending in NUL, which is exactly the REG_SZ data
    // expected for `lpdata` / `cbdata`.
    let status = unsafe {
        RegSetValueExW(
            key,
            PCWSTR(value_name.as_ptr()),
            None,
            REG_SZ,
            Some(command_bytes.as_slice()),
        )
    };
    // SAFETY: `key` was opened successfully and is closed exactly once here.
    unsafe {
        let _ = RegCloseKey(key);
    }
    if status != ERROR_SUCCESS {
        return Err(PlatformError::OperationFailed(format!(
            "failed to write HKCU\\{RUN_SUBKEY}\\{AUTOSTART_VALUE_NAME} for launch-at-login (Windows error {})",
            status.0
        )));
    }
    Ok(())
}

#[cfg(windows)]
fn disable_autostart() -> Result<(), PlatformError> {
    use windows::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
    use windows::Win32::System::Registry::{
        HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, RegCloseKey, RegDeleteValueW, RegOpenKeyExW,
    };
    use windows::core::PCWSTR;

    let subkey = wide_null(RUN_SUBKEY);
    let value_name = wide_null(AUTOSTART_VALUE_NAME);

    let mut key = HKEY::default();
    // SAFETY: `subkey` is a NUL-terminated wide string and `key` is a valid out-pointer.
    let status = unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(subkey.as_ptr()),
            None,
            KEY_SET_VALUE,
            &mut key,
        )
    };
    if status == ERROR_FILE_NOT_FOUND {
        // The Run key itself does not exist, so there is nothing registered.
        return Ok(());
    }
    if status != ERROR_SUCCESS {
        return Err(PlatformError::OperationFailed(format!(
            "failed to open HKCU\\{RUN_SUBKEY} for launch-at-login (Windows error {})",
            status.0
        )));
    }

    // SAFETY: `key` was opened successfully and `value_name` is NUL-terminated.
    let status = unsafe { RegDeleteValueW(key, PCWSTR(value_name.as_ptr())) };
    // SAFETY: `key` was opened successfully and is closed exactly once here.
    unsafe {
        let _ = RegCloseKey(key);
    }
    if status == ERROR_SUCCESS || status == ERROR_FILE_NOT_FOUND {
        Ok(())
    } else {
        Err(PlatformError::OperationFailed(format!(
            "failed to delete HKCU\\{RUN_SUBKEY}\\{AUTOSTART_VALUE_NAME} for launch-at-login (Windows error {})",
            status.0
        )))
    }
}

#[cfg(windows)]
fn query_autostart() -> Result<bool, PlatformError> {
    use windows::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
    use windows::Win32::System::Registry::{
        HKEY, HKEY_CURRENT_USER, KEY_QUERY_VALUE, REG_SZ, REG_VALUE_TYPE, RegCloseKey,
        RegOpenKeyExW, RegQueryValueExW,
    };
    use windows::core::PCWSTR;

    let subkey = wide_null(RUN_SUBKEY);
    let value_name = wide_null(AUTOSTART_VALUE_NAME);

    let mut key = HKEY::default();
    // SAFETY: `subkey` is a NUL-terminated wide string and `key` is a valid out-pointer.
    let status = unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(subkey.as_ptr()),
            None,
            KEY_QUERY_VALUE,
            &mut key,
        )
    };
    if status == ERROR_FILE_NOT_FOUND {
        return Ok(false);
    }
    if status != ERROR_SUCCESS {
        return Err(PlatformError::OperationFailed(format!(
            "failed to open HKCU\\{RUN_SUBKEY} for launch-at-login (Windows error {})",
            status.0
        )));
    }

    // First query the size and type without a buffer.
    let mut value_type = REG_VALUE_TYPE::default();
    let mut size: u32 = 0;
    // SAFETY: `key` is valid; `value_name` is NUL-terminated; all out-pointers are valid for
    // the duration of the call.
    let status = unsafe {
        RegQueryValueExW(
            key,
            PCWSTR(value_name.as_ptr()),
            None,
            Some(&mut value_type),
            None,
            Some(&mut size),
        )
    };
    if status == ERROR_FILE_NOT_FOUND {
        // SAFETY: `key` was opened successfully and is closed exactly once here.
        unsafe {
            let _ = RegCloseKey(key);
        }
        return Ok(false);
    }
    if status != ERROR_SUCCESS {
        // SAFETY: `key` was opened successfully and is closed exactly once here.
        unsafe {
            let _ = RegCloseKey(key);
        }
        return Err(PlatformError::OperationFailed(format!(
            "failed to query HKCU\\{RUN_SUBKEY}\\{AUTOSTART_VALUE_NAME} (Windows error {})",
            status.0
        )));
    }

    // Bound the allocation: a REG_SZ command line has no legitimate reason to be huge.
    if size > 64 * 1024 {
        // SAFETY: `key` was opened successfully and is closed exactly once here.
        unsafe {
            let _ = RegCloseKey(key);
        }
        return Err(PlatformError::OperationFailed(format!(
            "HKCU\\{RUN_SUBKEY}\\{AUTOSTART_VALUE_NAME} is unexpectedly large ({size} bytes)"
        )));
    }

    let mut buffer = vec![0u8; size as usize];
    let mut read_size = size;
    // SAFETY: `key` is valid; `buffer` is writable for `read_size` bytes; `value_name` is
    // NUL-terminated. `read_size` is updated with the number of bytes actually written.
    let status = unsafe {
        RegQueryValueExW(
            key,
            PCWSTR(value_name.as_ptr()),
            None,
            Some(&mut value_type),
            Some(buffer.as_mut_ptr()),
            Some(&mut read_size),
        )
    };
    // SAFETY: `key` was opened successfully and is closed exactly once here.
    unsafe {
        let _ = RegCloseKey(key);
    }
    if status != ERROR_SUCCESS {
        return Err(PlatformError::OperationFailed(format!(
            "failed to read HKCU\\{RUN_SUBKEY}\\{AUTOSTART_VALUE_NAME} (Windows error {})",
            status.0
        )));
    }
    if value_type != REG_SZ {
        // Some other kind of value with our name is not a Launch-at-login registration.
        return Ok(false);
    }
    Ok(read_size > 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(any(windows, test))]
    #[test]
    fn command_line_quotes_exe_and_passes_background_arg() {
        let line = autostart_command_line(Path::new(r"C:\Program Files\Luma\luma.exe")).unwrap();
        assert_eq!(line, r#""C:\Program Files\Luma\luma.exe" --background"#);
        assert_eq!(AUTOSTART_BACKGROUND_ARG, "--background");
        assert_eq!(AUTOSTART_VALUE_NAME, "Luma");

        let plain = autostart_command_line(Path::new(r"C:\Luma\luma.exe")).unwrap();
        assert_eq!(plain, r#""C:\Luma\luma.exe" --background"#);
    }

    #[test]
    fn command_line_rejects_empty_and_quoted_paths() {
        assert!(matches!(
            autostart_command_line(Path::new("")),
            Err(PlatformError::OperationFailed(_))
        ));
        assert!(matches!(
            autostart_command_line(Path::new("C:\\bad\"path\\luma.exe")),
            Err(PlatformError::OperationFailed(_))
        ));
    }

    #[cfg(not(windows))]
    #[test]
    fn preview_build_reports_launch_at_login_as_unsupported() {
        for enabled in [true, false] {
            match launch_at_login(enabled) {
                Err(PlatformError::Unsupported(message)) => {
                    assert!(message.contains("launch_at_login"));
                    assert!(message.contains("Windows"));
                }
                other => panic!("expected Unsupported for enabled={enabled}, got {other:?}"),
            }
        }
        assert_eq!(launch_at_login_enabled().unwrap(), false);
    }

    /// 手动冒烟测试：会写入/删除真实用户的 HKCU Run 键值，仅在 Windows 真机上显式运行。
    ///
    /// `cargo test -p luma-platform-windows -- --ignored launch_at_login_registry_smoke`
    #[cfg(windows)]
    #[test]
    #[ignore = "modifies the real HKCU Run key; run explicitly on a Windows machine"]
    fn launch_at_login_registry_smoke() {
        let was_enabled = launch_at_login_enabled().expect("query initial state");
        launch_at_login(true).expect("enable launch at login");
        assert!(launch_at_login_enabled().expect("query after enable"));
        launch_at_login(false).expect("disable launch at login");
        assert!(!launch_at_login_enabled().expect("query after disable"));
        if was_enabled {
            launch_at_login(true).expect("restore previous state");
        }
    }
}
