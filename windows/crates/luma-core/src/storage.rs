//! 本地 JSON 存储工具：安全读取与原子写入。
//!
//! - [`load_json`]：文件缺失、读取失败、内容损坏或不是合法 UTF-8 时一律回退 `T::default()`，
//!   绝不 panic（容忍 UTF-8 BOM）。
//! - [`save_json_atomic`]：先在相同目录写唯一临时文件并 `sync_all` 刷盘，再用 `rename` 原子替换；
//!   自动创建父目录；失败时清理临时文件并保留原文件。

use std::ffi::OsString;
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::Serialize;
use serde::de::DeserializeOwned;

use crate::settings::Language;

/// 存储错误；`message(language)` 提供中英文文案，`Display` 默认中文。
#[derive(Debug)]
pub enum StorageError {
    /// 序列化失败（尚未创建或修改目标文件）。
    Serialize(serde_json::Error),
    /// 文件系统操作失败；`action` 是内部动作标识，`message` 会翻成可读描述。
    Io {
        path: PathBuf,
        action: &'static str,
        source: io::Error,
    },
}

fn action_text(action: &'static str, language: Language) -> &'static str {
    match (action, language) {
        ("create_dir", Language::Zh) => "创建父目录",
        ("create_dir", Language::En) => "create parent directory",
        ("create_temp", Language::Zh) => "创建临时文件",
        ("create_temp", Language::En) => "create temporary file",
        ("write_temp", Language::Zh) => "写入临时文件",
        ("write_temp", Language::En) => "write temporary file",
        ("resolve", Language::Zh) => "解析目标路径",
        ("resolve", Language::En) => "resolve target path",
        ("rename", Language::Zh) => "原子替换目标文件",
        ("rename", Language::En) => "atomically replace the target file",
        _ => "访问文件",
    }
}

impl StorageError {
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (StorageError::Serialize(error), Language::Zh) => {
                format!("无法序列化为 JSON：{error}")
            }
            (StorageError::Serialize(error), Language::En) => {
                format!("Failed to serialize JSON: {error}")
            }
            (StorageError::Io { path, action, source }, Language::Zh) => {
                format!(
                    "{}失败（{}）：{source}",
                    action_text(action, Language::Zh),
                    path.display()
                )
            }
            (StorageError::Io { path, action, source }, Language::En) => {
                format!(
                    "Failed to {} ({}): {source}",
                    action_text(action, Language::En),
                    path.display()
                )
            }
        }
    }
}

impl fmt::Display for StorageError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for StorageError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            StorageError::Serialize(error) => Some(error),
            StorageError::Io { source, .. } => Some(source),
        }
    }
}

impl From<serde_json::Error> for StorageError {
    fn from(error: serde_json::Error) -> Self {
        StorageError::Serialize(error)
    }
}

/// 安全读取 JSON：文件不存在、读取失败、为空、损坏或不是合法 UTF-8 时都返回 `T::default()`。
/// 不会 panic，也不会修改文件。容忍开头的 UTF-8 BOM。
pub fn load_json<T: Default + DeserializeOwned>(path: impl AsRef<Path>) -> T {
    let path = path.as_ref();
    let bytes = match fs::read(path) {
        Ok(bytes) => bytes,
        Err(_) => return T::default(),
    };
    let Some(text) = bytes.strip_prefix(b"\xEF\xBB\xBF") else {
        return serde_json::from_slice::<T>(&bytes).unwrap_or_default();
    };
    serde_json::from_slice::<T>(text).unwrap_or_default()
}

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

fn create_temp_file(dir: &Path, file_name: &std::ffi::OsStr) -> Result<(PathBuf, File), StorageError> {
    let mut base = OsString::from(".");
    base.push(file_name);
    base.push(".tmp");
    for _ in 0..64 {
        let counter = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let mut candidate = base.clone();
        candidate.push(format!("-{}-{}-{}", std::process::id(), nanos, counter));
        let temp_path = dir.join(&candidate);
        match OpenOptions::new().write(true).create_new(true).open(&temp_path) {
            Ok(file) => return Ok((temp_path, file)),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(source) => {
                return Err(StorageError::Io {
                    path: temp_path,
                    action: "create_temp",
                    source,
                });
            }
        }
    }
    Err(StorageError::Io {
        path: dir.join(&base),
        action: "create_temp",
        source: io::Error::new(
            io::ErrorKind::AlreadyExists,
            "could not allocate a unique temporary file name",
        ),
    })
}

/// 原子写入 JSON：
///
/// 1. 先序列化（pretty JSON，2 空格缩进，末尾带换行）；序列化失败不会触碰目标文件；
/// 2. 自动创建父目录；
/// 3. 在目标文件所在目录创建唯一临时文件，写入并 `flush` + `sync_all` 刷盘；
/// 4. 用 `rename` 替换目标文件（Windows 的 `MoveFileExW` 与 Unix 的 `rename` 都是原子替换）；
/// 5. 任何一步失败都会清理临时文件，原文件保持不变。
pub fn save_json_atomic<T: Serialize + ?Sized>(
    path: impl AsRef<Path>,
    value: &T,
) -> Result<(), StorageError> {
    let path = path.as_ref();
    let mut bytes = serde_json::to_vec_pretty(value).map_err(StorageError::Serialize)?;
    bytes.push(b'\n');

    let parent = match path.parent() {
        Some(parent) if !parent.as_os_str().is_empty() => parent,
        _ => Path::new("."),
    };
    fs::create_dir_all(parent).map_err(|source| StorageError::Io {
        path: parent.to_path_buf(),
        action: "create_dir",
        source,
    })?;

    let file_name = path.file_name().ok_or_else(|| StorageError::Io {
        path: path.to_path_buf(),
        action: "resolve",
        source: io::Error::new(io::ErrorKind::InvalidInput, "path has no file name"),
    })?;

    let (temp_path, mut file) = create_temp_file(parent, file_name)?;
    let write_result = (|| -> io::Result<()> {
        file.write_all(&bytes)?;
        file.flush()?;
        file.sync_all()?;
        Ok(())
    })();
    drop(file);
    if let Err(source) = write_result {
        let _ = fs::remove_file(&temp_path);
        return Err(StorageError::Io {
            path: temp_path,
            action: "write_temp",
            source,
        });
    }

    if let Err(source) = fs::rename(&temp_path, path) {
        let _ = fs::remove_file(&temp_path);
        return Err(StorageError::Io {
            path: path.to_path_buf(),
            action: "rename",
            source,
        });
    }

    // 尽量把目录项也刷盘（Unix 上才可对目录 fsync）；失败不影响已经完成的原子替换。
    #[cfg(unix)]
    {
        if let Ok(directory) = File::open(parent) {
            let _ = directory.sync_all();
        }
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Serialize;
    use std::collections::BTreeMap;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "luma-core-test-{tag}-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn file_names(dir: &Path) -> Vec<String> {
        let mut names: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        names
    }

    #[derive(Debug, Clone, PartialEq, Default, Serialize, serde::Deserialize)]
    #[serde(default, rename_all = "camelCase")]
    struct Sample {
        name: String,
        count: u32,
        tags: Vec<String>,
        nested: BTreeMap<String, i32>,
    }

    struct FailingSerialize;

    impl Serialize for FailingSerialize {
        fn serialize<S: serde::Serializer>(&self, _serializer: S) -> Result<S::Ok, S::Error> {
            Err(serde::ser::Error::custom("intentional failure"))
        }
    }

    #[test]
    fn save_creates_parents_and_load_round_trips() {
        let dir = temp_dir("roundtrip");
        let path = dir.join("nested").join("deeper").join("settings.json");
        let mut value = Sample {
            name: "Luma".into(),
            count: 42,
            tags: vec!["a".into(), "中文".into()],
            nested: BTreeMap::from([("x".into(), 1), ("y".into(), -2)]),
        };
        value.nested.insert("z".into(), 3);

        save_json_atomic(&path, &value).unwrap();
        assert!(path.is_file());
        // 目标目录里只有目标文件，没有遗留临时文件。
        let nested_dir = path.parent().unwrap();
        assert_eq!(file_names(nested_dir), vec!["settings.json"]);
        // 落盘内容是格式化 JSON，以换行结尾。
        let text = fs::read_to_string(&path).unwrap();
        assert!(text.ends_with('\n'));
        assert!(text.contains("\n  \"name\": \"Luma\""), "{text}");
        assert!(text.contains("中文"), "{text}");
        assert_eq!(load_json::<Sample>(&path), value);

        // 覆盖写入另一个值。
        let replacement = Sample {
            name: "Luma 2".into(),
            count: 7,
            tags: vec![],
            nested: BTreeMap::new(),
        };
        save_json_atomic(&path, &replacement).unwrap();
        assert_eq!(load_json::<Sample>(&path), replacement);
        assert_eq!(file_names(nested_dir), vec!["settings.json"]);

        // 同一目录下不同文件互不影响。
        let other = nested_dir.join("other.json");
        save_json_atomic(&other, &value).unwrap();
        assert_eq!(load_json::<Sample>(&other), value);
        assert_eq!(load_json::<Sample>(&path), replacement);

        // 支持 ?Sized 的标量值。
        let scalar = nested_dir.join("scalar.json");
        save_json_atomic(&scalar, "hello").unwrap();
        assert_eq!(load_json::<String>(&scalar), "hello");
        save_json_atomic(&scalar, &[1, 2, 3]).unwrap();
        assert_eq!(load_json::<Vec<i32>>(&scalar), vec![1, 2, 3]);

        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn saving_json_with_camel_case_struct_is_deterministic() {
        let dir = temp_dir("keys");
        let path = dir.join("data.json");
        let value = Sample {
            name: "x".into(),
            count: 1,
            tags: vec![],
            nested: BTreeMap::new(),
        };
        save_json_atomic(&path, &value).unwrap();
        let first = fs::read_to_string(&path).unwrap();
        assert!(first.contains("\"name\": \"x\""), "{first}");
        save_json_atomic(&path, &value).unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), first);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn load_falls_back_to_default_on_missing_or_broken_files() {
        let dir = temp_dir("fallback");
        let path = dir.join("missing.json");
        assert_eq!(load_json::<Sample>(&path), Sample::default());
        assert_eq!(load_json::<Vec<String>>(&path), Vec::<String>::new());
        assert_eq!(load_json::<u32>(&path), 0);
        assert!(!path.exists(), "load must not create files");

        let corrupted = dir.join("corrupted.json");
        fs::write(&corrupted, b"{\"name\": \"x\", ").unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        fs::write(&corrupted, b"not json at all").unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        fs::write(&corrupted, b"").unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        fs::write(&corrupted, [0xff, 0xfe, 0x00, 0x80]).unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        fs::write(&corrupted, b"[]").unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        fs::write(&corrupted, b"{\"count\": \"not a number\"}").unwrap();
        assert_eq!(load_json::<Sample>(&corrupted), Sample::default());
        // 文件保持不变。
        assert_eq!(fs::read(&corrupted).unwrap(), b"{\"count\": \"not a number\"}");

        // 缺字段与未知字段：按 Default + serde(default) 补齐/忽略。
        let partial = dir.join("partial.json");
        fs::write(&partial, br#"{"name":"partial","unknown":true}"#).unwrap();
        let parsed = load_json::<Sample>(&partial);
        assert_eq!(parsed.name, "partial");
        assert_eq!(parsed.count, 0);
        assert!(parsed.tags.is_empty());

        // UTF-8 BOM 也能读。
        let bom = dir.join("bom.json");
        fs::write(&bom, b"\xEF\xBB\xBF{\"name\":\"bom\",\"count\":9}").unwrap();
        let parsed = load_json::<Sample>(&bom);
        assert_eq!(parsed.name, "bom");
        assert_eq!(parsed.count, 9);

        // 目录路径无法读取 → 默认值。
        assert_eq!(load_json::<Sample>(&dir), Sample::default());

        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn serialization_failure_leaves_existing_file_untouched() {
        let dir = temp_dir("serialize");
        let path = dir.join("data.json");
        let original = Sample {
            name: "original".into(),
            count: 1,
            tags: vec![],
            nested: BTreeMap::new(),
        };
        save_json_atomic(&path, &original).unwrap();
        let before = fs::read(&path).unwrap();

        let error = save_json_atomic(&path, &FailingSerialize).unwrap_err();
        match &error {
            StorageError::Serialize(inner) => assert!(inner.to_string().contains("intentional failure")),
            other => panic!("unexpected error: {other:?}"),
        }
        assert!(error.to_string().contains("无法序列化为 JSON"));
        assert!(error.message(Language::En).contains("Failed to serialize JSON"));
        assert_eq!(fs::read(&path).unwrap(), before);
        assert_eq!(load_json::<Sample>(&path), original);
        assert_eq!(file_names(&dir), vec!["data.json"]);

        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn io_failures_return_errors_and_leave_no_temp_files() {
        let dir = temp_dir("io");
        // 父路径是普通文件：create_dir_all 失败，返回 Io 错误而不是 panic。
        let blocker = dir.join("blocker");
        fs::write(&blocker, b"file").unwrap();
        let target = blocker.join("child").join("data.json");
        let error = save_json_atomic(&target, &Sample::default()).unwrap_err();
        match &error {
            StorageError::Io { action, .. } => assert_eq!(*action, "create_dir"),
            other => panic!("unexpected error: {other:?}"),
        }
        assert!(error.to_string().contains("创建父目录"));
        assert!(error.message(Language::En).contains("create parent directory"));
        assert!(error.to_string().contains("blocker"));

        // 目标是目录：rename 失败，临时文件被清理，目录保持不变。
        let directory_target = dir.join("target-dir");
        fs::create_dir(&directory_target).unwrap();
        let error = save_json_atomic(&directory_target, &Sample::default()).unwrap_err();
        match &error {
            StorageError::Io { action, .. } => assert_eq!(*action, "rename"),
            other => panic!("unexpected error: {other:?}"),
        }
        assert!(error.to_string().contains("原子替换"));
        assert!(!error.message(Language::En).is_empty());

        // 根路径没有文件名。
        let error = save_json_atomic(Path::new("/"), &Sample::default()).unwrap_err();
        assert!(matches!(error, StorageError::Io { .. }));
        assert!(error.to_string().contains("解析目标路径"));

        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn default_impl_and_error_source_work() {
        let sample = Sample::default();
        assert_eq!(sample.name, "");
        assert_eq!(sample.count, 0);

        let error = StorageError::Serialize(
            serde_json::from_str::<Sample>("{").unwrap_err(),
        );
        assert!(std::error::Error::source(&error).is_some());
        // 可用 ? 把 serde_json::Error 转成 StorageError。
        let converted: StorageError = serde_json::from_str::<Sample>("{").unwrap_err().into();
        assert!(matches!(converted, StorageError::Serialize(_)));
    }
}
