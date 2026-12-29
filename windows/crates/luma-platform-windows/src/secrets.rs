//! 密钥存储：[`SecretStore`]。
//!
//! # 存储格式（`secrets.json`，版本 1）
//!
//! ```json
//! {
//!   "version": 1,
//!   "protection": "dpapi-current-user",
//!   "note": "Encrypted with Windows DPAPI (CurrentUser scope). ...",
//!   "entries": {
//!     "ai.api_key": "<base64(DPAPI ciphertext)>"
//!   }
//! }
//! ```
//!
//! * **Windows（`cfg(windows)`）**：每个值单独用 `CryptProtectData`（`CurrentUser` 作用域，
//!   无 UI）加密，密文以标准 base64 写入 `entries`。读取时用 `CryptUnprotectData` 解密。
//!   密文只能被同一 Windows 用户在同一台机器上解开；换用户、换机器或数据被篡改会返回
//!   [`PlatformError::Crypto`]。
//! * **非 Windows 预览降级**：`protection` 明确写成
//!   `"preview-insecure-base64-plaintext"`，`note` 写明 *NOT SECURE*，`entries` 只是
//!   **明文 base64**，没有任何加密。仅供 macOS 预览/联调，**不得**当作安全存储使用。
//!   在 Unix 上会尽量把密钥目录设为 `0700`、密钥文件设为 `0600`，但这不能替代加密。
//!
//! 保护方式不匹配的文件（例如把 Windows 产出的 DPAPI 文件拿到预览构建读取，或反之）
//! 会被拒绝并返回 [`PlatformError::ProtectionMismatch`]，不会静默当成空库或覆盖。
//!
//! 写入是原子的：同目录临时文件（创建即 `0600`）→ `write_all` → `sync_all` →
//! `rename` 覆盖 `secrets.json`；失败时清理临时文件，不留下半写文件。进程内所有
//! [`SecretStore`] 实例共享一把写锁，避免并发 read-modify-write 丢更新（跨进程并发
//! 写入不在本 crate 的保证范围内，应用应为单实例）。

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64;
use serde::{Deserialize, Serialize};

use crate::PlatformError;
use crate::paths::data_dir;

const STORE_VERSION: u32 = 1;
const SECRETS_FILE_NAME: &str = "secrets.json";

#[cfg(windows)]
const CURRENT_PROTECTION: &str = "dpapi-current-user";
#[cfg(windows)]
const STORE_NOTE: &str = "Encrypted with Windows DPAPI (CurrentUser scope). \
Protects against other Windows users on this machine, not against code running as the same user; \
not a hardware-backed keystore.";

#[cfg(not(windows))]
const CURRENT_PROTECTION: &str = "preview-insecure-base64-plaintext";
#[cfg(not(windows))]
const STORE_NOTE: &str = "PREVIEW ONLY - NOT SECURE: values are base64-encoded plaintext, \
not encrypted or protected. Do not store real secrets with this preview backend.";

/// 进程内所有密钥文件操作的串行锁。
///
/// 单次 `set` 是“读文件 → 修改 → 原子替换”，没有这把锁时两个线程可能基于同一旧快照
/// 写回，导致其中一个更新丢失。[`SecretStore`] 只保存路径，因此锁是模块级的。
static STORE_LOCK: Mutex<()> = Mutex::new(());

/// 密钥保护后端。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SecretBackend {
    /// Windows 原生：DPAPI，`CurrentUser` 作用域（`CryptProtectData` / `CryptUnprotectData`）。
    DpapiCurrentUser,
    /// 非 Windows 预览降级：明文 base64 落盘，**不安全**，不得用于真实密钥。
    PreviewInsecure,
}

impl SecretBackend {
    /// 当前构建实际使用的保护后端。
    pub const fn current() -> Self {
        #[cfg(windows)]
        {
            Self::DpapiCurrentUser
        }
        #[cfg(not(windows))]
        {
            Self::PreviewInsecure
        }
    }

    /// 是否为真正的静态加密保护。仅 [`SecretBackend::DpapiCurrentUser`] 返回 `true`。
    pub const fn is_secure(self) -> bool {
        matches!(self, Self::DpapiCurrentUser)
    }

    /// 与 `secrets.json` 中 `protection` 字段一致的稳定标识。
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::DpapiCurrentUser => "dpapi-current-user",
            Self::PreviewInsecure => "preview-insecure-base64-plaintext",
        }
    }
}

impl std::fmt::Display for SecretBackend {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_str())
    }
}

/// 当前构建使用的密钥保护后端。
pub fn current_secret_backend() -> SecretBackend {
    SecretBackend::current()
}

/// 基于 JSON 文件的密钥存储。
///
/// * 默认位置：`data_dir()/secrets.json`（Windows：`%LOCALAPPDATA%\Luma\secrets.json`）。
/// * 测试或隔离场景请用 [`SecretStore::new_in`]，避免触碰真实用户数据。
/// * 所有方法都可在多线程间共享（内部有进程级串行锁）；`get` / `set` / `delete` 返回
///   `Result`，不会因为文件损坏、DPAPI 失败或权限问题而 panic。
#[derive(Debug, Clone)]
pub struct SecretStore {
    path: PathBuf,
}

impl Default for SecretStore {
    fn default() -> Self {
        Self::new()
    }
}

impl SecretStore {
    /// 使用默认路径 `data_dir()/secrets.json`；不触碰磁盘，首次写入时才创建目录/文件。
    pub fn new() -> Self {
        Self {
            path: data_dir().join(SECRETS_FILE_NAME),
        }
    }

    /// 使用指定目录下的 `secrets.json`（测试、备份恢复或自定义位置）。
    ///
    /// 该目录应专用于密钥存储；若目录不存在，首次写入时会自动创建并尽量收紧为 `0700`。
    /// 已存在目录的权限不会被修改。
    pub fn new_in(dir: impl AsRef<Path>) -> Self {
        Self {
            path: dir.as_ref().join(SECRETS_FILE_NAME),
        }
    }

    /// 直接指定 `secrets.json` 文件路径。
    pub fn from_file(path: impl Into<PathBuf>) -> Self {
        Self { path: path.into() }
    }

    /// 密钥文件路径。
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// 当前构建使用的保护后端。
    pub fn backend(&self) -> SecretBackend {
        SecretBackend::current()
    }

    /// 当前构建下密钥是否真正受保护（预览构建返回 `false`）。
    pub fn is_secure(&self) -> bool {
        self.backend().is_secure()
    }

    /// 写入或覆盖 `key` 对应的密钥值，并原子持久化。
    ///
    /// `key` 不能为空、全空白或包含控制字符；`value` 可以是任意 UTF-8 字符串（包括空串）。
    pub fn set(&self, key: &str, value: &str) -> Result<(), PlatformError> {
        validate_key(key)?;
        let _guard = lock_store();

        let mut file = match self.load_raw()? {
            Some(file) => file,
            None => empty_store_file(),
        };
        let sealed = seal(value.as_bytes())?;
        let encoded = BASE64.encode(sealed.as_slice());
        // `sealed` 离开作用域时会清零（预览后端下它就是明文副本）。
        drop(sealed);

        file.entries.insert(key.to_owned(), encoded);
        file.version = STORE_VERSION;
        file.protection = CURRENT_PROTECTION.to_owned();
        file.note = Some(STORE_NOTE.to_owned());
        self.save_atomic(&file)
    }

    /// 读取 `key` 对应的密钥值；键不存在（或文件尚不存在）时返回 `Ok(None)`。
    ///
    /// 文件损坏、保护方式不匹配或 DPAPI 解密失败时返回 `Err`，不会把错误伪装成
    /// “没有这个键”。
    pub fn get(&self, key: &str) -> Result<Option<String>, PlatformError> {
        validate_key(key)?;
        let _guard = lock_store();

        let Some(file) = self.load_raw()? else {
            return Ok(None);
        };
        let Some(encoded) = file.entries.get(key) else {
            return Ok(None);
        };
        let sealed = BASE64
            .decode(encoded)
            .map_err(|error| PlatformError::CorruptStore {
                path: self.path.clone(),
                message: format!("entry {key:?} is not valid base64: {error}"),
            })?;
        let plain = open_sealed(ZeroizingVec::new(sealed))?;
        match String::from_utf8(plain.into_vec()) {
            Ok(value) => Ok(Some(value)),
            Err(error) => {
                let mut bytes = error.into_bytes();
                zeroize(&mut bytes);
                Err(PlatformError::CorruptStore {
                    path: self.path.clone(),
                    message: format!("entry {key:?} is not valid UTF-8"),
                })
            }
        }
    }

    /// 删除 `key`；键不存在时是幂等的空操作（`Ok(())`）。
    pub fn delete(&self, key: &str) -> Result<(), PlatformError> {
        validate_key(key)?;
        let _guard = lock_store();

        let Some(mut file) = self.load_raw()? else {
            return Ok(());
        };
        if file.entries.remove(key).is_some() {
            self.save_atomic(&file)?;
        }
        Ok(())
    }

    /// 列出已保存的键名（按字典序），不读取/解密任何值。
    pub fn keys(&self) -> Result<Vec<String>, PlatformError> {
        let _guard = lock_store();
        let keys = self
            .load_raw()?
            .map(|file| file.entries.into_keys().collect())
            .unwrap_or_default();
        Ok(keys)
    }

    /// 读取并校验密钥文件；文件不存在返回 `Ok(None)`。
    ///
    /// 不在此处解密所有值：`get` 只解密请求的条目，`set` 只加密新值，避免一个损坏条目
    /// 阻塞其他键的写入。
    fn load_raw(&self) -> Result<Option<SecretsFile>, PlatformError> {
        let bytes = match fs::read(&self.path) {
            Ok(bytes) => bytes,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error.into()),
        };

        // Best effort: an existing preview secrets file may have been created with a
        // permissive umask. Tighten it when we read it.
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&self.path, fs::Permissions::from_mode(0o600));
        }

        let file: SecretsFile =
            serde_json::from_slice(&bytes).map_err(|error| PlatformError::CorruptStore {
                path: self.path.clone(),
                message: format!("invalid JSON: {error}"),
            })?;
        if file.version != STORE_VERSION {
            return Err(PlatformError::UnsupportedStoreVersion {
                path: self.path.clone(),
                version: file.version,
            });
        }
        if file.protection != CURRENT_PROTECTION {
            return Err(PlatformError::ProtectionMismatch {
                path: self.path.clone(),
                expected: CURRENT_PROTECTION,
                found: file.protection,
            });
        }
        Ok(Some(file))
    }

    /// 序列化并原子写入密钥文件。
    fn save_atomic(&self, file: &SecretsFile) -> Result<(), PlatformError> {
        let parent = self
            .path
            .parent()
            .filter(|parent| !parent.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."));
        create_private_dir(parent)?;

        let mut bytes = serde_json::to_vec_pretty(file)?;
        bytes.push(b'\n');

        let file_name = self
            .path
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| SECRETS_FILE_NAME.to_owned());
        static TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

        let (temp_path, mut temp_file) = loop {
            let sequence = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
            let candidate = parent.join(format!(
                ".{file_name}.tmp-{}-{sequence}",
                std::process::id()
            ));
            match open_private_new(&candidate) {
                Ok(temp_file) => break (candidate, temp_file),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(error) => return Err(error.into()),
            }
        };

        let write_result = (|| -> io::Result<()> {
            temp_file.write_all(&bytes)?;
            temp_file.sync_all()?;
            Ok(())
        })();
        drop(temp_file);
        if let Err(error) = write_result {
            let _ = fs::remove_file(&temp_path);
            return Err(error.into());
        }
        if let Err(error) = fs::rename(&temp_path, &self.path) {
            let _ = fs::remove_file(&temp_path);
            return Err(error.into());
        }

        // Best effort: persist the directory entry change on Unix. Windows does not
        // support opening directories as regular files for fsync; the file contents
        // themselves are already flushed by `sync_all` above.
        #[cfg(unix)]
        if let Ok(directory) = File::open(parent) {
            let _ = directory.sync_all();
        }

        Ok(())
    }
}

/// `secrets.json` 的磁盘格式。
#[derive(Debug, Serialize, Deserialize)]
struct SecretsFile {
    version: u32,
    protection: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    note: Option<String>,
    #[serde(default)]
    entries: BTreeMap<String, String>,
}

fn empty_store_file() -> SecretsFile {
    SecretsFile {
        version: STORE_VERSION,
        protection: CURRENT_PROTECTION.to_owned(),
        note: Some(STORE_NOTE.to_owned()),
        entries: BTreeMap::new(),
    }
}

fn validate_key(key: &str) -> Result<(), PlatformError> {
    if key.trim().is_empty() {
        return Err(PlatformError::InvalidInput(
            "secret key must not be empty or whitespace-only".to_owned(),
        ));
    }
    if key.chars().any(char::is_control) {
        return Err(PlatformError::InvalidInput(
            "secret key must not contain control characters".to_owned(),
        ));
    }
    Ok(())
}

fn lock_store() -> std::sync::MutexGuard<'static, ()> {
    // A panic while holding the lock cannot leave a partially written secrets file
    // (writes are atomic), so recovering from a poisoned mutex is safe.
    STORE_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// 创建专用密钥目录：新目录使用 `0700`（Unix）；已存在目录保持原权限。
fn create_private_dir(dir: &Path) -> io::Result<()> {
    if dir.is_dir() {
        return Ok(());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
        let mut builder = fs::DirBuilder::new();
        builder.recursive(true).mode(0o700);
        match builder.create(dir) {
            Ok(()) => {}
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists && dir.is_dir() => {}
            Err(error) => return Err(error),
        }
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
        Ok(())
    }
    #[cfg(not(unix))]
    {
        fs::create_dir_all(dir)
    }
}

/// 在同一目录内创建新的私有临时文件（Unix 上权限为 `0600`）。
fn open_private_new(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let file = options.open(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        // The process umask normally cannot make the file *more* permissive than 0600,
        // but set it explicitly so the guarantee does not depend on umask behaviour.
        let _ = file.set_permissions(fs::Permissions::from_mode(0o600));
    }
    Ok(file)
}

// ---------------------------------------------------------------------------
// Zeroization helpers (best effort)
// ---------------------------------------------------------------------------

/// 在 `Drop` 时清零内容的字节缓冲区，用于明文 / 密钥临时副本。
struct ZeroizingVec(Vec<u8>);

impl ZeroizingVec {
    fn new(bytes: Vec<u8>) -> Self {
        Self(bytes)
    }

    fn as_slice(&self) -> &[u8] {
        &self.0
    }

    /// 把所有权交给调用方（例如直接转成 `String`，避免再复制一份明文）。
    fn into_vec(mut self) -> Vec<u8> {
        std::mem::take(&mut self.0)
    }
}

impl Drop for ZeroizingVec {
    fn drop(&mut self) {
        zeroize(&mut self.0);
    }
}

/// 尽力清零缓冲区：使用 `write_volatile` 防止优化器消除，并用编译器栅栏阻止重排。
fn zeroize(bytes: &mut [u8]) {
    for byte in bytes.iter_mut() {
        // SAFETY: `byte` is a valid, aligned, non-null pointer into the slice.
        unsafe { std::ptr::write_volatile(byte, 0) };
    }
    std::sync::atomic::compiler_fence(Ordering::SeqCst);
}

// ---------------------------------------------------------------------------
// Platform protection backends
// ---------------------------------------------------------------------------

/// Windows DPAPI 负载的首字节标记。
///
/// 先加一个字节再交给 DPAPI：既保证空字符串也以非空负载调用 `CryptProtectData`（避免
/// 某些 Windows 版本对零长度输入返回参数错误），也用来识别解出的负载是否来自本实现。
#[cfg(windows)]
const DPAPI_PAYLOAD_MARKER: u8 = 0x01;

/// 加密/封存一个明文值，返回待 base64 编码的字节。
///
/// * Windows：`0x01 || plaintext` 的 DPAPI 密文。
/// * 预览：明文原样返回（上层会明确标记为不安全）。
#[cfg(windows)]
fn seal(plaintext: &[u8]) -> Result<ZeroizingVec, PlatformError> {
    let mut payload = Vec::with_capacity(plaintext.len() + 1);
    payload.push(DPAPI_PAYLOAD_MARKER);
    payload.extend_from_slice(plaintext);
    let result = dpapi_protect(&payload);
    zeroize(&mut payload);
    Ok(ZeroizingVec::new(result?))
}

/// 解封一个已 base64 解码的条目。
#[cfg(windows)]
fn open_sealed(sealed: ZeroizingVec) -> Result<ZeroizingVec, PlatformError> {
    let payload = ZeroizingVec::new(dpapi_unprotect(sealed.as_slice())?);
    let bytes = payload.as_slice();
    if bytes.first().copied() != Some(DPAPI_PAYLOAD_MARKER) {
        return Err(PlatformError::Crypto(
            "DPAPI plaintext has an unexpected payload format".to_owned(),
        ));
    }
    // Copy the plaintext without the marker into a zeroizing buffer; `payload` (which still
    // holds the marker + plaintext) is wiped on drop.
    Ok(ZeroizingVec::new(bytes[1..].to_vec()))
}

#[cfg(not(windows))]
fn seal(plaintext: &[u8]) -> Result<ZeroizingVec, PlatformError> {
    // Preview degradation: deliberately no encryption. The file is explicitly marked
    // `preview-insecure-base64-plaintext`; never present this as protected storage.
    Ok(ZeroizingVec::new(plaintext.to_vec()))
}

#[cfg(not(windows))]
fn open_sealed(sealed: ZeroizingVec) -> Result<ZeroizingVec, PlatformError> {
    Ok(sealed)
}

/// DPAPI `CurrentUser` 加密（`CryptProtectData`，无 UI）。
#[cfg(windows)]
fn dpapi_protect(plaintext: &[u8]) -> Result<Vec<u8>, PlatformError> {
    use windows::Win32::Security::Cryptography::{
        CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData,
    };
    use windows::core::PCWSTR;

    /// UTF-16 `"Luma secret"` + NUL，仅作 DPAPI 描述用途，不含秘密。
    const DESCRIPTION: [u16; 12] = [
        b'L' as u16,
        b'u' as u16,
        b'm' as u16,
        b'a' as u16,
        b' ' as u16,
        b's' as u16,
        b'e' as u16,
        b'c' as u16,
        b'r' as u16,
        b'e' as u16,
        b't' as u16,
        0,
    ];

    let length: u32 = plaintext.len().try_into().map_err(|_| {
        PlatformError::Crypto("secret value is too large to protect with DPAPI".to_owned())
    })?;

    // Work on a mutable copy so the input blob points at valid writable memory and the
    // copy can be wiped afterwards.
    let mut input = plaintext.to_vec();
    let mut empty_placeholder = 0u8;
    let input_blob = CRYPT_INTEGER_BLOB {
        cbData: length,
        pbData: if input.is_empty() {
            &mut empty_placeholder as *mut u8
        } else {
            input.as_mut_ptr()
        },
    };

    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: `input_blob` points to `input` (or a valid placeholder) for `length` bytes;
    // `output` is a valid out-pointer that DPAPI fills with a LocalAlloc-owned buffer on
    // success. No optional entropy / prompt structs are supplied, so the default
    // CurrentUser scope is used and no UI can be shown because of
    // CRYPTPROTECT_UI_FORBIDDEN.
    let result = unsafe {
        CryptProtectData(
            &input_blob,
            PCWSTR(DESCRIPTION.as_ptr()),
            None,
            None,
            None,
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        )
    };
    zeroize(&mut input);
    result.map_err(|error| PlatformError::Crypto(format!("CryptProtectData failed: {error}")))?;

    // SAFETY: on success DPAPI returned an owned blob that must be freed with LocalFree.
    Ok(unsafe { take_dpapi_blob(&mut output) })
}

/// DPAPI `CurrentUser` 解密（`CryptUnprotectData`，无 UI）。
#[cfg(windows)]
fn dpapi_unprotect(ciphertext: &[u8]) -> Result<Vec<u8>, PlatformError> {
    use windows::Win32::Security::Cryptography::{
        CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptUnprotectData,
    };

    let length: u32 = ciphertext.len().try_into().map_err(|_| {
        PlatformError::Crypto("ciphertext is too large to unprotect with DPAPI".to_owned())
    })?;
    let mut input = ciphertext.to_vec();
    let input_blob = CRYPT_INTEGER_BLOB {
        cbData: length,
        pbData: input.as_mut_ptr(),
    };

    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: `input_blob` points to `input` for `length` bytes; `output` is a valid
    // out-pointer filled with a LocalAlloc-owned buffer on success. A null description
    // out-pointer is allowed and the default CurrentUser scope is used.
    let result = unsafe {
        CryptUnprotectData(
            &input_blob,
            None,
            None,
            None,
            None,
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        )
    };
    zeroize(&mut input);
    result.map_err(|error| {
        PlatformError::Crypto(format!(
            "CryptUnprotectData failed (data belongs to another Windows user/machine or is corrupted): {error}"
        ))
    })?;

    // SAFETY: on success DPAPI returned an owned plaintext blob that must be freed with
    // LocalFree; `take_dpapi_blob` copies, wipes and frees it.
    Ok(unsafe { take_dpapi_blob(&mut output) })
}

/// 复制 DPAPI 返回的 `CRYPT_INTEGER_BLOB`，清零其底层缓冲区并用 `LocalFree` 释放。
///
/// # Safety
///
/// `blob` 必须是成功的 `CryptProtectData` / `CryptUnprotectData` 调用填充的输出；成功时
/// 其 `pbData` 要么为空，要么是由 `LocalAlloc` 分配、长度为 `cbData` 的缓冲区，且未被释放。
#[cfg(windows)]
unsafe fn take_dpapi_blob(
    blob: &mut windows::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB,
) -> Vec<u8> {
    use windows::Win32::Foundation::{HLOCAL, LocalFree};

    if blob.pbData.is_null() {
        return Vec::new();
    }
    let length = blob.cbData as usize;
    let bytes = if length == 0 {
        Vec::new()
    } else {
        // SAFETY: DPAPI guarantees `pbData` is readable for `cbData` bytes on success.
        unsafe { std::slice::from_raw_parts(blob.pbData, length).to_vec() }
    };
    if length > 0 {
        // Wipe the DPAPI-owned buffer before handing it back to the allocator: for
        // CryptUnprotectData this buffer contains plaintext secret bytes.
        // SAFETY: `pbData` is valid and writable for `cbData` bytes.
        unsafe { std::ptr::write_bytes(blob.pbData, 0, length) };
    }
    // SAFETY: the buffer came from DPAPI (LocalAlloc) and has not been freed yet.
    // `LocalFree` returns null on success; the return value is not an error code.
    unsafe {
        let _ = LocalFree(Some(HLOCAL(blob.pbData.cast())));
    }
    blob.pbData = std::ptr::null_mut();
    blob.cbData = 0;
    bytes
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::TempDir;
    use serde_json::{Value, json};

    fn store_in(temp: &TempDir) -> SecretStore {
        SecretStore::new_in(temp.path())
    }

    fn read_json(store: &SecretStore) -> Value {
        let bytes = fs::read(store.path()).expect("read secrets.json");
        serde_json::from_slice(&bytes).expect("secrets.json is valid JSON")
    }

    #[test]
    fn default_store_lives_in_data_dir() {
        assert_eq!(
            SecretStore::new().path(),
            crate::paths::data_dir().join("secrets.json")
        );
        assert_eq!(
            SecretStore::default().path(),
            crate::paths::data_dir().join("secrets.json")
        );
        assert_eq!(
            SecretStore::new_in("/tmp/luma-test-dir").path(),
            Path::new("/tmp/luma-test-dir/secrets.json")
        );
        assert_eq!(
            SecretStore::from_file("/tmp/luma-test-file.json").path(),
            Path::new("/tmp/luma-test-file.json")
        );
    }

    #[test]
    fn roundtrip_persists_across_instances() {
        let temp = TempDir::new("secrets-roundtrip");
        let store = store_in(&temp);

        assert_eq!(store.get("ai.api_key").unwrap(), None);
        assert!(store.keys().unwrap().is_empty());
        assert!(!store.path().exists(), "reads must not create the file");

        store.set("ai.api_key", "sk-test-1234567890").unwrap();
        assert_eq!(
            store.get("ai.api_key").unwrap().as_deref(),
            Some("sk-test-1234567890")
        );
        assert_eq!(store.keys().unwrap(), vec!["ai.api_key".to_owned()]);

        // A fresh instance pointing at the same directory sees persisted data.
        let reopened = store_in(&temp);
        assert_eq!(
            reopened.get("ai.api_key").unwrap().as_deref(),
            Some("sk-test-1234567890")
        );

        // Overwrite.
        reopened.set("ai.api_key", "sk-rotated").unwrap();
        assert_eq!(
            store.get("ai.api_key").unwrap().as_deref(),
            Some("sk-rotated")
        );

        // Add a second key; both survive.
        store
            .set("twofactor.account.1", "JBSWY3DPEHPK3PXP")
            .unwrap();
        let mut keys = store.keys().unwrap();
        keys.sort();
        assert_eq!(
            keys,
            vec!["ai.api_key".to_owned(), "twofactor.account.1".to_owned()]
        );

        // Delete one, then the other; deletion is idempotent.
        store.delete("ai.api_key").unwrap();
        assert_eq!(store.get("ai.api_key").unwrap(), None);
        assert_eq!(
            store.get("twofactor.account.1").unwrap().as_deref(),
            Some("JBSWY3DPEHPK3PXP")
        );
        store.delete("ai.api_key").unwrap();
        store.delete("twofactor.account.1").unwrap();
        assert_eq!(store.get("twofactor.account.1").unwrap(), None);
        assert!(store.keys().unwrap().is_empty());
    }

    #[test]
    fn clone_shares_the_same_store() {
        let temp = TempDir::new("secrets-clone");
        let store = store_in(&temp);
        let clone = store.clone();
        clone.set("shared", "value").unwrap();
        assert_eq!(store.get("shared").unwrap().as_deref(), Some("value"));
    }

    #[test]
    fn handles_empty_unicode_and_special_values() {
        let temp = TempDir::new("secrets-values");
        let store = store_in(&temp);

        let cases = [
            ("empty", ""),
            ("spaces", "   "),
            ("unicode", "密码-🔐-pässwörd"),
            ("multiline", "line1\nline2\r\n\ttab \"quotes\" \\ backslash"),
            ("nul", "before\0after"),
            ("json-ish", r#"{"nested": [1, 2, 3], "s": "x"}"#),
            ("账户/1", "密钥值"),
        ];
        for (key, value) in cases {
            store.set(key, value).unwrap();
            assert_eq!(
                store.get(key).unwrap().as_deref(),
                Some(value),
                "roundtrip failed for key {key:?}"
            );
        }
        for (key, _) in cases {
            store.delete(key).unwrap();
            assert_eq!(store.get(key).unwrap(), None);
        }
    }

    #[test]
    fn rejects_invalid_keys() {
        let temp = TempDir::new("secrets-keys");
        let store = store_in(&temp);
        for bad in ["", "   ", "\t\n", "a\nb", "a\0b", "carriage\rreturn"] {
            assert!(
                matches!(store.set(bad, "value"), Err(PlatformError::InvalidInput(_))),
                "set should reject key {bad:?}"
            );
            assert!(
                matches!(store.get(bad), Err(PlatformError::InvalidInput(_))),
                "get should reject key {bad:?}"
            );
            assert!(
                matches!(store.delete(bad), Err(PlatformError::InvalidInput(_))),
                "delete should reject key {bad:?}"
            );
        }
        assert!(!store.path().exists());
    }

    #[test]
    fn file_format_is_versioned_marked_and_not_plaintext() {
        let temp = TempDir::new("secrets-format");
        let store = store_in(&temp);
        let secret = "super-secret-value-0123456789";
        store.set("demo.key", secret).unwrap();

        let raw = fs::read_to_string(store.path()).unwrap();
        assert!(
            !raw.contains(secret),
            "raw secrets.json must not contain the plaintext secret"
        );

        let json = read_json(&store);
        assert_eq!(json["version"], json!(1));
        assert_eq!(json["protection"], json!(CURRENT_PROTECTION));
        assert_eq!(json["entries"].as_object().unwrap().len(), 1);
        let encoded = json["entries"]["demo.key"].as_str().unwrap();
        assert_ne!(encoded, secret);
        assert_eq!(json["note"].as_str().unwrap(), STORE_NOTE);

        // The file's protection marker must be honest about the backend.
        if cfg!(windows) {
            assert_eq!(json["protection"], json!("dpapi-current-user"));
            assert!(json["note"].as_str().unwrap().contains("DPAPI"));
            assert!(store.is_secure());
            assert!(SecretBackend::current().is_secure());
            // The stored bytes are DPAPI ciphertext, not base64(plaintext).
            let decoded = BASE64.decode(encoded).unwrap();
            assert_ne!(decoded, secret.as_bytes());
            assert_ne!(decoded, secret.as_bytes().to_vec());
        } else {
            assert_eq!(
                json["protection"],
                json!("preview-insecure-base64-plaintext")
            );
            let note = json["note"].as_str().unwrap();
            assert!(note.contains("PREVIEW ONLY"));
            assert!(note.contains("NOT SECURE"));
            assert!(!store.is_secure());
            assert!(!SecretBackend::current().is_secure());
            // Preview stores plaintext, only base64-encoded for JSON transport.
            let decoded = BASE64.decode(encoded).unwrap();
            assert_eq!(decoded, secret.as_bytes());
        }
    }

    #[test]
    fn corrupt_store_is_reported_and_never_overwritten() {
        let temp = TempDir::new("secrets-corrupt");
        let store = store_in(&temp);
        let garbage = b"{ this is not valid json";
        fs::write(store.path(), garbage).unwrap();

        assert!(matches!(
            store.get("k"),
            Err(PlatformError::CorruptStore { .. })
        ));
        assert!(matches!(
            store.set("k", "v"),
            Err(PlatformError::CorruptStore { .. })
        ));
        assert!(matches!(
            store.delete("k"),
            Err(PlatformError::CorruptStore { .. })
        ));
        assert!(matches!(
            store.keys(),
            Err(PlatformError::CorruptStore { .. })
        ));
        assert_eq!(
            fs::read(store.path()).unwrap(),
            garbage,
            "a corrupt store must be preserved for inspection/recovery, not overwritten"
        );
    }

    #[test]
    fn unsupported_version_is_rejected() {
        let temp = TempDir::new("secrets-version");
        let store = store_in(&temp);
        let file = json!({
            "version": 999,
            "protection": CURRENT_PROTECTION,
            "entries": { "k": "dg==" },
        });
        fs::write(store.path(), file.to_string()).unwrap();

        match store.get("k") {
            Err(PlatformError::UnsupportedStoreVersion { version, path }) => {
                assert_eq!(version, 999);
                assert_eq!(path, store.path());
            }
            other => panic!("expected UnsupportedStoreVersion, got {other:?}"),
        }
        assert!(matches!(
            store.set("other", "value"),
            Err(PlatformError::UnsupportedStoreVersion { .. })
        ));
    }

    #[test]
    fn protection_mismatch_is_rejected() {
        let temp = TempDir::new("secrets-mismatch");
        let store = store_in(&temp);
        let other = if cfg!(windows) {
            "preview-insecure-base64-plaintext"
        } else {
            "dpapi-current-user"
        };
        let file = json!({
            "version": 1,
            "protection": other,
            "note": "from another build",
            "entries": { "k": "dg==" },
        });
        fs::write(store.path(), file.to_string()).unwrap();

        match store.get("k") {
            Err(PlatformError::ProtectionMismatch {
                expected,
                found,
                path,
            }) => {
                assert_eq!(expected, CURRENT_PROTECTION);
                assert_eq!(found, other);
                assert_eq!(path, store.path());
            }
            other => panic!("expected ProtectionMismatch, got {other:?}"),
        }
        // A set must not silently convert / overwrite a mismatched store either.
        assert!(matches!(
            store.set("new", "value"),
            Err(PlatformError::ProtectionMismatch { .. })
        ));
    }

    #[test]
    fn missing_entries_are_none_not_errors() {
        let temp = TempDir::new("secrets-missing");
        let store = store_in(&temp);
        store.set("present", "value").unwrap();
        assert_eq!(store.get("absent").unwrap(), None);
        store.delete("absent").unwrap();
        assert_eq!(store.get("present").unwrap().as_deref(), Some("value"));
    }

    #[cfg(unix)]
    #[test]
    fn preview_file_and_directory_permissions_are_tightened() {
        use std::os::unix::fs::PermissionsExt;

        let temp = TempDir::new("secrets-perms");
        let private_dir = temp.path().join("private");
        let store = SecretStore::new_in(&private_dir);
        store.set("k", "v").unwrap();

        let dir_mode = fs::metadata(&private_dir).unwrap().permissions().mode() & 0o777;
        assert_eq!(dir_mode, 0o700, "new secret directory should be 0700");
        let file_mode = fs::metadata(store.path()).unwrap().permissions().mode() & 0o777;
        assert_eq!(file_mode, 0o600, "secrets.json should be 0600");

        // No temp files left behind.
        let names: Vec<String> = fs::read_dir(&private_dir)
            .unwrap()
            .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(names, vec!["secrets.json".to_owned()]);

        // Reading an existing overly-permissive file tightens it back to 0600.
        fs::set_permissions(store.path(), fs::Permissions::from_mode(0o644)).unwrap();
        assert_eq!(store.get("k").unwrap().as_deref(), Some("v"));
        let tightened = fs::metadata(store.path()).unwrap().permissions().mode() & 0o777;
        assert_eq!(tightened, 0o600);
    }

    #[test]
    fn atomic_write_leaves_only_the_store_file() {
        let temp = TempDir::new("secrets-atomic");
        let store = store_in(&temp);
        store.set("a", "1").unwrap();
        store.set("b", "2").unwrap();
        store.delete("a").unwrap();

        let mut names: Vec<String> = fs::read_dir(temp.path())
            .unwrap()
            .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        assert_eq!(names, vec!["secrets.json".to_owned()]);
        assert_eq!(store.get("b").unwrap().as_deref(), Some("2"));
        assert_eq!(store.get("a").unwrap(), None);
    }

    #[test]
    fn concurrent_writers_do_not_lose_updates() {
        use std::sync::Arc;

        let temp = TempDir::new("secrets-concurrent");
        let store = Arc::new(store_in(&temp));
        let mut handles = Vec::new();
        for worker in 0..4u32 {
            let store = Arc::clone(&store);
            handles.push(std::thread::spawn(move || {
                for index in 0..8u32 {
                    let key = format!("worker.{worker}.{index}");
                    let value = format!("value-{worker}-{index}");
                    store.set(&key, &value).unwrap();
                    assert_eq!(store.get(&key).unwrap().as_deref(), Some(value.as_str()));
                }
            }));
        }
        for handle in handles {
            handle.join().expect("worker thread must not panic");
        }

        let reopened = store_in(&temp);
        let keys = reopened.keys().unwrap();
        assert_eq!(keys.len(), 32, "all concurrent writes must survive");
        for worker in 0..4u32 {
            for index in 0..8u32 {
                let key = format!("worker.{worker}.{index}");
                let value = format!("value-{worker}-{index}");
                assert_eq!(reopened.get(&key).unwrap().as_deref(), Some(value.as_str()));
            }
        }
    }

    #[cfg(not(windows))]
    #[test]
    fn preview_backend_is_plaintext_and_documented_as_insecure() {
        let backend = SecretBackend::current();
        assert_eq!(backend, SecretBackend::PreviewInsecure);
        assert!(!backend.is_secure());
        assert_eq!(backend.as_str(), "preview-insecure-base64-plaintext");
        assert!(!backend.to_string().contains("dpapi"));
        let sealed = seal(b"hello").unwrap();
        assert_eq!(sealed.as_slice(), b"hello");
    }

    #[cfg(not(windows))]
    #[test]
    fn preview_rejects_invalid_base64_entry() {
        let temp = TempDir::new("secrets-bad-entry");
        let store = store_in(&temp);
        let file = json!({
            "version": 1,
            "protection": CURRENT_PROTECTION,
            "entries": { "broken": "!!! not base64 !!!" },
        });
        fs::write(store.path(), file.to_string()).unwrap();
        assert!(matches!(
            store.get("broken"),
            Err(PlatformError::CorruptStore { .. })
        ));
    }

    #[cfg(windows)]
    #[test]
    fn dpapi_roundtrip_empty_and_unicode_values() {
        for value in ["", "short", "密码-🔐-pässwörd", &"x".repeat(4096)] {
            let sealed = seal(value.as_bytes()).unwrap();
            assert_ne!(
                sealed.as_slice(),
                value.as_bytes(),
                "DPAPI ciphertext must differ from plaintext"
            );
            let opened = open_sealed(sealed).unwrap();
            assert_eq!(opened.as_slice(), value.as_bytes());
        }
    }

    #[cfg(windows)]
    #[test]
    fn dpapi_rejects_tampered_or_garbage_ciphertext() {
        let sealed = seal(b"top secret").unwrap();
        let mut tampered = sealed.as_slice().to_vec();
        let last = tampered.len() - 1;
        tampered[last] ^= 0xff;
        assert!(matches!(
            open_sealed(ZeroizingVec::new(tampered)),
            Err(PlatformError::Crypto(_))
        ));
        assert!(matches!(
            open_sealed(ZeroizingVec::new(b"not dpapi ciphertext".to_vec())),
            Err(PlatformError::Crypto(_))
        ));
        assert!(matches!(
            open_sealed(ZeroizingVec::new(Vec::new())),
            Err(PlatformError::Crypto(_))
        ));
    }

    #[cfg(windows)]
    #[test]
    fn dpapi_store_roundtrip_on_windows() {
        let temp = TempDir::new("secrets-dpapi");
        let store = store_in(&temp);
        store.set("dpapi.key", "windows-secret").unwrap();
        assert_eq!(
            store.get("dpapi.key").unwrap().as_deref(),
            Some("windows-secret")
        );
        let reopened = store_in(&temp);
        assert_eq!(
            reopened.get("dpapi.key").unwrap().as_deref(),
            Some("windows-secret")
        );
        reopened.delete("dpapi.key").unwrap();
        assert_eq!(reopened.get("dpapi.key").unwrap(), None);
    }
}
