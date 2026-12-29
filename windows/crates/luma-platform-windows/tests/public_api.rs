//! 从 crate 外部验证公开 API 的可用性、签名与基本语义。
//!
//! 这些测试不触碰真实用户目录、真实系统剪贴板，也不会实际打开外部程序。

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use luma_platform_windows as platform;
use platform::{
    ClipboardData, PlatformError, SecretBackend, SecretStore, cache_dir, current_secret_backend,
    data_dir, downloads_dir, ensure_dir, is_native_windows, is_windows_preview, launch_at_login,
    launch_at_login_enabled, open_path, open_url, platform_name, read_clipboard,
    reveal_in_file_manager, write_clipboard_image, write_clipboard_text,
};

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!(
            "luma-platform-public-{tag}-{}-{nanos}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir_all(&path).expect("create temp dir");
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

#[test]
fn path_helpers_return_expected_shapes_without_creating_directories() {
    let data = data_dir();
    let cache = cache_dir();
    let downloads = downloads_dir();

    assert!(data.is_absolute());
    assert!(cache.is_absolute());
    assert!(downloads.is_absolute());
    assert!(data.ends_with("Luma"));
    assert!(cache.ends_with("Luma"));
    assert!(downloads.ends_with("Luma"));
    assert_ne!(data, cache);
    assert_ne!(data, downloads);
    assert_eq!(platform::APP_DIR_NAME, "Luma");

    #[cfg(windows)]
    {
        if let Some(local) = std::env::var_os("LOCALAPPDATA").filter(|value| !value.is_empty()) {
            assert_eq!(data, PathBuf::from(local).join("Luma"));
        }
        assert_eq!(cache, data.join("cache"));
    }

    #[cfg(target_os = "macos")]
    {
        assert!(data.ends_with("Library/Application Support/Luma"));
        assert!(cache.ends_with("Library/Caches/Luma"));
        assert!(downloads.ends_with("Downloads/Luma"));
    }
}

#[test]
fn ensure_dir_creates_nested_temp_directories_and_is_idempotent() {
    let temp = TempDir::new("ensure");
    let nested = temp.path().join("one").join("two").join("three");
    ensure_dir(&nested).expect("ensure nested dir");
    assert!(nested.is_dir());
    ensure_dir(&nested).expect("ensure existing dir");
    assert!(nested.is_dir());
}

#[test]
fn secret_store_public_api_roundtrip_in_isolated_directory() {
    let temp = TempDir::new("secrets");
    let store = SecretStore::new_in(temp.path());

    // Clone + Default are part of the public contract; Send + Sync allow sharing across threads.
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<SecretStore>();
    let _clone = store.clone();
    let _default: SecretStore = SecretStore::default();

    assert_eq!(store.path(), temp.path().join("secrets.json"));
    assert_eq!(store.backend(), current_secret_backend());
    assert_eq!(store.is_secure(), cfg!(windows));
    if cfg!(windows) {
        assert_eq!(current_secret_backend(), SecretBackend::DpapiCurrentUser);
        assert_eq!(store.backend().as_str(), "dpapi-current-user");
    } else {
        assert_eq!(current_secret_backend(), SecretBackend::PreviewInsecure);
        assert!(
            !store.is_secure(),
            "preview backend must never claim to be secure"
        );
        assert!(store.backend().as_str().contains("preview-insecure"));
    }

    // Missing key / missing file.
    let missing: Option<String> = store.get("missing").expect("get on missing file");
    assert_eq!(missing, None);
    store.delete("missing").expect("delete is idempotent");
    assert!(!store.path().exists());

    // set -> get -> keys -> overwrite -> delete.
    store.set("ai.api_key", "sk-integration-test").unwrap();
    assert_eq!(
        store.get("ai.api_key").unwrap().as_deref(),
        Some("sk-integration-test")
    );
    assert_eq!(store.keys().unwrap(), vec!["ai.api_key".to_owned()]);
    store.set("ai.api_key", "sk-rotated").unwrap();
    assert_eq!(
        store.get("ai.api_key").unwrap().as_deref(),
        Some("sk-rotated")
    );

    // Another instance sees the persisted state.
    let reopened = SecretStore::from_file(temp.path().join("secrets.json"));
    assert_eq!(
        reopened.get("ai.api_key").unwrap().as_deref(),
        Some("sk-rotated")
    );

    store.delete("ai.api_key").unwrap();
    assert_eq!(store.get("ai.api_key").unwrap(), None);
    assert!(store.keys().unwrap().is_empty());

    // Invalid keys surface as InvalidInput, not panics.
    let error = store.set("", "value").expect_err("empty key rejected");
    assert!(
        matches!(error, PlatformError::InvalidInput(_)),
        "got {error}"
    );
    let error = store
        .get("bad\nkey")
        .expect_err("control char key rejected");
    assert!(
        matches!(error, PlatformError::InvalidInput(_)),
        "got {error}"
    );
}

#[test]
fn secret_store_new_in_does_not_touch_real_data_dir() {
    // Constructing stores must not create files or directories; only writing to an
    // isolated store creates that store's own file under the temp directory.
    let _default = SecretStore::new();
    let temp = TempDir::new("secrets-new-in");
    let isolated = SecretStore::new_in(temp.path().join("does-not-exist-yet"));
    assert!(!isolated.path().exists());
    isolated.set("k", "v").unwrap();
    assert!(isolated.path().exists());
    assert!(isolated.path().starts_with(temp.path()));
}

#[test]
fn clipboard_public_types_and_invalid_png_handling() {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<ClipboardData>();

    let text = ClipboardData::Text("hello".to_owned());
    assert_eq!(text, ClipboardData::Text("hello".to_owned()));
    let image = ClipboardData::Image {
        png: vec![0x89, b'P', b'N', b'G'],
        width: 2,
        height: 3,
    };
    match image {
        ClipboardData::Image { png, width, height } => {
            assert_eq!(png.len(), 4);
            assert_eq!((width, height), (2, 3));
        }
        ClipboardData::Text(_) => panic!("expected image"),
    }

    // Invalid PNG is rejected before any OS clipboard access, so this is safe in tests.
    let error = write_clipboard_image(b"not a png").expect_err("invalid PNG must be rejected");
    assert!(
        matches!(error, PlatformError::InvalidInput(_)),
        "got {error}"
    );

    // These are intentionally not executed here: reading/writing the real clipboard is an
    // OS-global side effect. `read_clipboard` and `write_clipboard_text` are type-checked
    // through function pointers instead.
    let _: fn() -> Option<ClipboardData> = read_clipboard;
    let _: fn(&str) -> Result<(), PlatformError> = write_clipboard_text;
    let _: fn(&[u8]) -> Result<(), PlatformError> = write_clipboard_image;
}

#[test]
fn open_helpers_validate_inputs_without_launching_programs() {
    let temp = TempDir::new("open");
    let missing = temp.path().join("missing.txt");

    match open_path(&missing) {
        Err(PlatformError::NotFound(path)) => assert_eq!(path, missing),
        other => panic!("expected NotFound, got {other:?}"),
    }
    match reveal_in_file_manager(&missing) {
        Err(PlatformError::NotFound(path)) => assert_eq!(path, missing),
        other => panic!("expected NotFound, got {other:?}"),
    }
    assert!(matches!(open_path(""), Err(PlatformError::InvalidInput(_))));
    assert!(matches!(
        reveal_in_file_manager(""),
        Err(PlatformError::InvalidInput(_))
    ));

    // Only http/https/mailto are permitted; everything else is rejected before spawning.
    for url in [
        "javascript:alert(1)",
        "file:///etc/passwd",
        "ms-settings:privacy",
        "cmd:/c calc",
        "not a url",
        "",
        "https://",
        "mailto:",
    ] {
        let error = open_url(url).expect_err("unsafe or malformed URL must be rejected");
        assert!(
            matches!(error, PlatformError::InvalidInput(_)),
            "{url}: unexpected error {error}"
        );
    }

    // The successful paths are only type-checked, not executed, so this test never opens
    // a browser / mail client / file manager.
    let _: fn(&str) -> Result<(), PlatformError> = open_url;
    let _: fn(PathBuf) -> Result<(), PlatformError> = open_path;
    let _: fn(PathBuf) -> Result<(), PlatformError> = reveal_in_file_manager;
}

#[test]
fn launch_at_login_has_stable_signature_and_degrades_on_preview() {
    // Signature check (no registry access is performed here on Windows).
    let _: fn(bool) -> Result<(), PlatformError> = launch_at_login;
    let _: fn() -> Result<bool, PlatformError> = launch_at_login_enabled;

    if cfg!(windows) {
        // Real registry access is intentionally not exercised from automated tests; see
        // the ignored `launch_at_login_registry_smoke` test in src/autostart.rs.
        let _ = launch_at_login_enabled;
    } else {
        for enabled in [true, false] {
            let error = launch_at_login(enabled)
                .expect_err("preview build must not claim to register a login item");
            assert!(
                matches!(error, PlatformError::Unsupported(_)),
                "expected Unsupported, got {error}"
            );
        }
        assert_eq!(
            launch_at_login_enabled().expect("preview query is infallible"),
            false
        );
    }
}

#[test]
fn platform_helpers_report_the_compiled_target() {
    assert_eq!(platform_name(), std::env::consts::OS);
    assert_eq!(is_native_windows(), cfg!(windows));
    assert_eq!(is_windows_preview(), !cfg!(windows));
    assert_ne!(is_native_windows(), is_windows_preview());
    if cfg!(windows) {
        assert_eq!(platform_name(), "windows");
    }
    if cfg!(target_os = "macos") {
        assert_eq!(platform_name(), "macos");
    }
}

#[test]
fn error_type_is_std_error_and_displayable() {
    fn assert_error<T: std::error::Error + Send + Sync + 'static>() {}
    assert_error::<PlatformError>();

    let error = PlatformError::NotFound(PathBuf::from("/tmp/missing"));
    let text = error.to_string();
    assert!(text.contains("/tmp/missing"));
    let boxed: Box<dyn std::error::Error + Send + Sync> = Box::new(error);
    assert!(!boxed.to_string().is_empty());
}
