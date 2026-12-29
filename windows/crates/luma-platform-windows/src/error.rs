//! 平台层错误类型。

use std::fmt;
use std::io;
use std::path::PathBuf;

/// `luma-platform-windows` 所有可失败操作的统一错误类型。
///
/// 错误信息不会包含密钥值；[`PlatformError::CorruptStore`] 只报告文件路径与解析原因。
#[derive(Debug)]
#[non_exhaustive]
pub enum PlatformError {
    /// 文件系统 / 进程 I/O 失败。
    Io(io::Error),
    /// 目标路径不存在。
    NotFound(PathBuf),
    /// 调用方传入了非法参数（空路径、非法 URL、非法密钥名、无效 PNG 等）。
    InvalidInput(String),
    /// 当前平台不支持该能力（仅可能在非 Windows 的未知 Unix/嵌入式平台出现）。
    Unsupported(String),
    /// 剪贴板被其他程序占用、不可用或格式转换失败。
    Clipboard(String),
    /// DPAPI 或其他密钥保护操作失败（例如密文属于其他用户/机器，或数据被篡改）。
    Crypto(String),
    /// `secrets.json` 存在但无法解析。
    CorruptStore {
        /// 出问题的密钥文件路径。
        path: PathBuf,
        /// 解析失败原因（不含密钥明文）。
        message: String,
    },
    /// 密钥文件版本不受支持。
    UnsupportedStoreVersion {
        /// 密钥文件路径。
        path: PathBuf,
        /// 文件中记录的版本号。
        version: u32,
    },
    /// 密钥文件的保护方式与当前构建不匹配（例如把 Windows DPAPI 文件拿到预览构建或
    /// 其他 Windows 用户下读取，或反之）。
    ProtectionMismatch {
        /// 密钥文件路径。
        path: PathBuf,
        /// 当前构建期望的 `protection` 标记。
        expected: &'static str,
        /// 文件里实际记录的 `protection` 标记。
        found: String,
    },
    /// JSON 序列化失败。
    Serialization(serde_json::Error),
    /// 外部命令（`open` / `xdg-open` 等）以非零状态退出。
    CommandFailed {
        /// 执行的程序路径。
        program: String,
        /// 退出码（被信号终止时为 `None`）。
        code: Option<i32>,
        /// 截断后的标准错误输出。
        stderr: String,
    },
    /// 系统调用返回失败但无法归入上述类别（例如 `ShellExecuteW` 返回错误码）。
    OperationFailed(String),
}

impl fmt::Display for PlatformError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(error) => write!(f, "I/O error: {error}"),
            Self::NotFound(path) => write!(f, "path not found: {}", path.display()),
            Self::InvalidInput(message) => write!(f, "invalid input: {message}"),
            Self::Unsupported(message) => write!(f, "unsupported operation: {message}"),
            Self::Clipboard(message) => write!(f, "clipboard error: {message}"),
            Self::Crypto(message) => write!(f, "secret protection error: {message}"),
            Self::CorruptStore { path, message } => {
                write!(f, "secret store is corrupt ({}): {message}", path.display())
            }
            Self::UnsupportedStoreVersion { path, version } => write!(
                f,
                "secret store {} has unsupported version {version}",
                path.display()
            ),
            Self::ProtectionMismatch {
                path,
                expected,
                found,
            } => write!(
                f,
                "secret store {} uses protection `{found}`, but this build expects `{expected}`",
                path.display()
            ),
            Self::Serialization(error) => write!(f, "JSON serialization error: {error}"),
            Self::CommandFailed {
                program,
                code,
                stderr,
            } => {
                write!(f, "`{program}` failed")?;
                if let Some(code) = code {
                    write!(f, " with exit code {code}")?;
                }
                if !stderr.is_empty() {
                    write!(f, ": {stderr}")?;
                }
                Ok(())
            }
            Self::OperationFailed(message) => write!(f, "operation failed: {message}"),
        }
    }
}

impl std::error::Error for PlatformError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(error) => Some(error),
            Self::Serialization(error) => Some(error),
            _ => None,
        }
    }
}

impl From<io::Error> for PlatformError {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

impl From<serde_json::Error> for PlatformError {
    fn from(error: serde_json::Error) -> Self {
        Self::Serialization(error)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_and_source_are_useful() {
        let error = PlatformError::NotFound(PathBuf::from("/tmp/luma-missing"));
        assert!(error.to_string().contains("/tmp/luma-missing"));
        assert!(std::error::Error::source(&error).is_none());

        let io_error = PlatformError::Io(io::Error::new(io::ErrorKind::PermissionDenied, "denied"));
        assert!(io_error.to_string().contains("denied"));
        assert!(std::error::Error::source(&io_error).is_some());

        let command_error = PlatformError::CommandFailed {
            program: "/usr/bin/open".to_owned(),
            code: Some(1),
            stderr: "boom".to_owned(),
        };
        let text = command_error.to_string();
        assert!(text.contains("/usr/bin/open"));
        assert!(text.contains("exit code 1"));
        assert!(text.contains("boom"));
    }

    #[test]
    fn error_is_send_sync_and_static() {
        fn assert_send_sync_static<T: Send + Sync + 'static>() {}
        assert_send_sync_static::<PlatformError>();
    }
}
