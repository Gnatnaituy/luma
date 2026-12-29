//! 剪贴板历史模型：条目、去重与保留策略（纯逻辑，不触碰系统剪贴板）。

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::settings::Language;

/// 剪贴板条目类型。JSON 取值：`text` / `link` / `image` / `file`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum ClipboardKind {
    #[default]
    Text,
    Link,
    Image,
    File,
}

impl ClipboardKind {
    pub const ALL: [ClipboardKind; 4] = [
        ClipboardKind::Text,
        ClipboardKind::Link,
        ClipboardKind::Image,
        ClipboardKind::File,
    ];

    /// 稳定的存储/协议取值。
    pub fn code(self) -> &'static str {
        match self {
            ClipboardKind::Text => "text",
            ClipboardKind::Link => "link",
            ClipboardKind::Image => "image",
            ClipboardKind::File => "file",
        }
    }

    /// 展示名称。
    pub fn title(self, language: Language) -> &'static str {
        match (self, language) {
            (ClipboardKind::Text, Language::Zh) => "文本",
            (ClipboardKind::Link, Language::Zh) => "链接",
            (ClipboardKind::Image, Language::Zh) => "图片",
            (ClipboardKind::File, Language::Zh) => "文件",
            (ClipboardKind::Text, Language::En) => "Text",
            (ClipboardKind::Link, Language::En) => "Link",
            (ClipboardKind::Image, Language::En) => "Image",
            (ClipboardKind::File, Language::En) => "File",
        }
    }
}

/// 一条剪贴板历史。
///
/// - `text`：Text 为原文，Link 为 URL；Image / File 可以为空。
/// - `image_path`：Image 条目在磁盘上的 PNG 文件路径（历史索引不内嵌图片字节）。
/// - `file_paths`：File 条目复制的文件路径列表。
/// - `copied_at_ms`：复制时刻（Unix 毫秒）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardEntry {
    pub id: Uuid,
    #[serde(default)]
    pub kind: ClipboardKind,
    #[serde(default)]
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub image_path: Option<String>,
    #[serde(default)]
    pub file_paths: Vec<String>,
    #[serde(default)]
    pub copied_at_ms: i64,
    #[serde(default)]
    pub is_favorite: bool,
}

impl ClipboardEntry {
    /// 文本条目（不自动判定为链接；调用方明确知道是链接时用 [`ClipboardEntry::new_link`]）。
    pub fn new_text(text: impl Into<String>, copied_at_ms: i64) -> Self {
        Self {
            id: Uuid::new_v4(),
            kind: ClipboardKind::Text,
            text: text.into(),
            image_path: None,
            file_paths: Vec::new(),
            copied_at_ms,
            is_favorite: false,
        }
    }

    /// 链接条目；`url` 原样保存，方便再次复制。
    pub fn new_link(url: impl Into<String>, copied_at_ms: i64) -> Self {
        Self {
            kind: ClipboardKind::Link,
            ..Self::new_text(url, copied_at_ms)
        }
    }

    /// 图片条目；`image_path` 是落盘后的 PNG 路径。
    pub fn new_image(image_path: impl Into<String>, copied_at_ms: i64) -> Self {
        Self {
            id: Uuid::new_v4(),
            kind: ClipboardKind::Image,
            text: String::new(),
            image_path: Some(image_path.into()),
            file_paths: Vec::new(),
            copied_at_ms,
            is_favorite: false,
        }
    }

    /// 文件条目；保留传入顺序。
    pub fn new_file(file_paths: Vec<String>, copied_at_ms: i64) -> Self {
        Self {
            id: Uuid::new_v4(),
            kind: ClipboardKind::File,
            text: String::new(),
            image_path: None,
            file_paths,
            copied_at_ms,
            is_favorite: false,
        }
    }

    /// 替换条目 id（导入、测试或从存储恢复时使用）。
    pub fn with_id(mut self, id: Uuid) -> Self {
        self.id = id;
        self
    }

    /// 列表主标题：文本/链接取原文；图片取本地化名称；文件取首个文件名与数量摘要。
    pub fn title(&self, language: Language) -> String {
        match self.kind {
            ClipboardKind::Text | ClipboardKind::Link => {
                let trimmed = self.text.trim();
                if trimmed.is_empty() {
                    self.kind.title(language).to_string()
                } else {
                    trimmed.to_string()
                }
            }
            ClipboardKind::Image => match (language, self.image_path.as_deref()) {
                (Language::Zh, _) => "剪贴板图片".to_string(),
                (Language::En, _) => "Clipboard Image".to_string(),
            },
            ClipboardKind::File => {
                let first = self
                    .file_paths
                    .first()
                    .map(|path| file_name(path))
                    .filter(|name| !name.is_empty());
                match (first, self.file_paths.len(), language) {
                    (Some(name), 1, _) => name.to_string(),
                    (Some(name), count, Language::Zh) => format!("{name} 等 {count} 个文件"),
                    (Some(name), count, Language::En) => {
                        let more = count - 1;
                        if more == 1 {
                            format!("{name} and 1 more file")
                        } else {
                            format!("{name} and {more} more files")
                        }
                    }
                    (None, _, Language::Zh) => "文件".to_string(),
                    (None, _, Language::En) => "File".to_string(),
                }
            }
        }
    }

    /// 内容去重键：同类型且同内容视为同一条目（不依赖 id 与时间）。
    pub fn dedupe_key(&self) -> String {
        let content = match self.kind {
            ClipboardKind::Text | ClipboardKind::Link => self.text.clone(),
            ClipboardKind::Image => self.image_path.clone().unwrap_or_default(),
            ClipboardKind::File => self.file_paths.join("\u{1f}"),
        };
        format!("{}:{content}", self.kind.code())
    }

    /// 简单关键词匹配（全部词命中，不区分大小写）；供剪贴板页本地过滤。
    /// 启动器的评分搜索请用 [`crate::search::search_score`]。
    pub fn matches_query(&self, query: &str) -> bool {
        let terms: Vec<String> = query
            .split_whitespace()
            .map(|term| term.to_lowercase())
            .collect();
        if terms.is_empty() {
            return false;
        }
        let mut haystack = String::new();
        haystack.push_str(&self.text);
        haystack.push(' ');
        for path in &self.file_paths {
            haystack.push_str(path);
            haystack.push(' ');
        }
        if let Some(path) = &self.image_path {
            haystack.push_str(path);
            haystack.push(' ');
        }
        for language in [Language::Zh, Language::En] {
            haystack.push_str(self.kind.title(language));
            haystack.push(' ');
        }
        let haystack = haystack.to_lowercase();
        terms.iter().all(|term| haystack.contains(term))
    }
}

fn file_name(path: &str) -> &str {
    let trimmed = path.trim_end_matches(['/', '\\']);
    trimmed
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(trimmed)
}

/// 把新条目记入历史（列表前端为最新），是剪贴板页唯一需要的写入入口：
///
/// - **去重**：已有相同内容（同类型且同 `dedupe_key`）时复用旧条目的 `id`、保留其收藏状态，
///   用新内容的时间与载荷替换后移到最前；
/// - **新条目**：直接插入最前；
/// - **数量上限**：`max_entries > 0` 时，从最旧的未收藏条目开始淘汰，收藏条目始终保留
///   （因此收藏数超过上限时，列表长度可以大于 `max_entries`）。
pub fn record_clipboard_entry(
    entries: &mut Vec<ClipboardEntry>,
    entry: ClipboardEntry,
    max_entries: usize,
) {
    let key = entry.dedupe_key();
    let mut merged = entry;
    if let Some(index) = entries.iter().position(|item| item.dedupe_key() == key) {
        let previous = entries.remove(index);
        merged.id = previous.id;
        merged.is_favorite = previous.is_favorite || merged.is_favorite;
    }
    entries.insert(0, merged);

    if max_entries > 0 {
        while entries.len() > max_entries {
            // 从尾部（最旧）找一个未收藏条目淘汰；全是收藏则停止。
            match entries.iter().rposition(|item| !item.is_favorite) {
                Some(index) => {
                    entries.remove(index);
                }
                None => break,
            }
        }
    }
}

/// 按时间保留策略清理：删除 `copied_at_ms < cutoff_ms` 且未收藏的条目，保留顺序不变。
pub fn prune_clipboard_entries(entries: &mut Vec<ClipboardEntry>, cutoff_ms: i64) {
    entries.retain(|item| item.is_favorite || item.copied_at_ms >= cutoff_ms);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text_entry(text: &str, at: i64) -> ClipboardEntry {
        ClipboardEntry::new_text(text, at)
    }

    #[test]
    fn constructors_set_expected_fields() {
        let text = ClipboardEntry::new_text("hello", 10);
        assert_eq!(text.kind, ClipboardKind::Text);
        assert_eq!(text.text, "hello");
        assert!(text.image_path.is_none());
        assert!(text.file_paths.is_empty());
        assert!(!text.is_favorite);

        let link = ClipboardEntry::new_link("https://example.com", 11);
        assert_eq!(link.kind, ClipboardKind::Link);
        assert_eq!(link.text, "https://example.com");

        let image = ClipboardEntry::new_image("images/a.png", 12);
        assert_eq!(image.kind, ClipboardKind::Image);
        assert_eq!(image.image_path.as_deref(), Some("images/a.png"));
        assert_eq!(image.text, "");

        let file = ClipboardEntry::new_file(vec!["C:\\a.txt".into(), "/b/c.pdf".into()], 13);
        assert_eq!(file.kind, ClipboardKind::File);
        assert_eq!(file.file_paths.len(), 2);
    }

    #[test]
    fn titles_are_localized_and_stable() {
        let text = text_entry("  hello world  ", 1);
        assert_eq!(text.title(Language::Zh), "hello world");
        assert_eq!(text.title(Language::En), "hello world");

        let empty = text_entry("   ", 1);
        assert_eq!(empty.title(Language::Zh), "文本");
        assert_eq!(empty.title(Language::En), "Text");

        let image = ClipboardEntry::new_image("a.png", 1);
        assert_eq!(image.title(Language::Zh), "剪贴板图片");
        assert_eq!(image.title(Language::En), "Clipboard Image");

        let single = ClipboardEntry::new_file(vec!["C:\\Users\\me\\报告.pdf".into()], 1);
        assert_eq!(single.title(Language::Zh), "报告.pdf");
        assert_eq!(single.title(Language::En), "报告.pdf");

        let many = ClipboardEntry::new_file(
            vec!["/tmp/a.txt".into(), "/tmp/b.txt".into(), "/tmp/c.txt".into()],
            1,
        );
        assert_eq!(many.title(Language::Zh), "a.txt 等 3 个文件");
        assert_eq!(many.title(Language::En), "a.txt and 2 more files");

        let two = ClipboardEntry::new_file(vec!["C:\\a.txt".into(), "C:\\b.txt".into()], 1);
        assert_eq!(two.title(Language::En), "a.txt and 1 more file");

        let none = ClipboardEntry::new_file(vec![], 1);
        assert_eq!(none.title(Language::Zh), "文件");
        assert_eq!(none.title(Language::En), "File");
    }

    #[test]
    fn serde_round_trip_is_camel_case() {
        let mut entry = ClipboardEntry::new_text("hello", 123);
        entry.is_favorite = true;
        let json = serde_json::to_string(&entry).unwrap();
        assert!(json.contains("\"copiedAtMs\":123"), "{json}");
        assert!(json.contains("\"isFavorite\":true"), "{json}");
        assert!(json.contains("\"filePaths\":[]"), "{json}");
        assert!(!json.contains("imagePath"), "None image path should be skipped: {json}");
        let back: ClipboardEntry = serde_json::from_str(&json).unwrap();
        assert_eq!(back, entry);

        let image = ClipboardEntry::new_image("images/x.png", 5);
        let json = serde_json::to_string(&image).unwrap();
        assert!(json.contains("\"imagePath\":\"images/x.png\""), "{json}");
        assert!(json.contains("\"kind\":\"image\""), "{json}");
        assert_eq!(serde_json::from_str::<ClipboardEntry>(&json).unwrap(), image);
    }

    #[test]
    fn dedupe_keeps_old_id_and_favorite_flag() {
        let mut entries = Vec::new();
        let mut first = text_entry("same", 100);
        first.is_favorite = true;
        let first_id = first.id;
        record_clipboard_entry(&mut entries, first, 10);
        record_clipboard_entry(&mut entries, text_entry("other", 200), 10);
        let mut again = text_entry("same", 300);
        again.is_favorite = false;
        record_clipboard_entry(&mut entries, again, 10);

        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].text, "same");
        assert_eq!(entries[0].id, first_id);
        assert!(entries[0].is_favorite);
        assert_eq!(entries[0].copied_at_ms, 300);

        // 新传入收藏也会被保留。
        let mut favorite_new = text_entry("fresh", 400);
        favorite_new.is_favorite = true;
        record_clipboard_entry(&mut entries, favorite_new, 10);
        let mut favorite_merge = text_entry("fresh", 500);
        favorite_merge.is_favorite = false;
        record_clipboard_entry(&mut entries, favorite_merge, 10);
        assert_eq!(entries.len(), 3);
        assert_eq!(entries[0].text, "fresh");
        assert!(entries[0].is_favorite);
        assert_eq!(entries[0].copied_at_ms, 500);
    }

    #[test]
    fn dedupe_distinguishes_kind_and_content() {
        let mut entries = Vec::new();
        record_clipboard_entry(&mut entries, ClipboardEntry::new_text("a", 1), 10);
        record_clipboard_entry(&mut entries, ClipboardEntry::new_link("a", 2), 10);
        record_clipboard_entry(&mut entries, ClipboardEntry::new_text("b", 3), 10);
        record_clipboard_entry(&mut entries, ClipboardEntry::new_file(vec!["a".into()], 4), 10);
        assert_eq!(entries.len(), 4);
        assert_eq!(entries[0].kind, ClipboardKind::File);
        assert_eq!(entries[1].text, "b");
        assert_eq!(entries[2].kind, ClipboardKind::Link);
        assert_eq!(entries[3].kind, ClipboardKind::Text);
    }

    #[test]
    fn record_enforces_limit_but_keeps_favorites() {
        let mut entries = Vec::new();
        let mut favorite = text_entry("fav", 1);
        favorite.is_favorite = true;
        record_clipboard_entry(&mut entries, favorite, 3);
        for i in 2..=6 {
            record_clipboard_entry(&mut entries, text_entry(&format!("item{i}"), i), 3);
        }
        assert_eq!(entries.len(), 3);
        assert!(entries.iter().any(|item| item.text == "fav"));
        assert_eq!(
            entries.iter().map(|item| item.text.as_str()).collect::<Vec<_>>(),
            vec!["item6", "item5", "fav"]
        );

        // 收藏数超过上限时全部保留。
        let mut entries = Vec::new();
        let mut a = text_entry("a", 1);
        a.is_favorite = true;
        let mut b = text_entry("b", 2);
        b.is_favorite = true;
        record_clipboard_entry(&mut entries, a, 1);
        record_clipboard_entry(&mut entries, b, 1);
        assert_eq!(entries.len(), 2);

        // max_entries = 0 表示不限制。
        let mut entries = Vec::new();
        for i in 0..10 {
            record_clipboard_entry(&mut entries, text_entry(&format!("n{i}"), i), 0);
        }
        assert_eq!(entries.len(), 10);
    }

    #[test]
    fn prune_removes_old_non_favorites() {
        let mut entries = vec![
            text_entry("new", 1_000),
            text_entry("cutoff", 500),
            text_entry("old", 499),
        ];
        entries[2].is_favorite = true;
        prune_clipboard_entries(&mut entries, 500);
        assert_eq!(
            entries.iter().map(|item| item.text.as_str()).collect::<Vec<_>>(),
            vec!["new", "cutoff", "old"]
        );
        let mut regular_old = text_entry("very old", 10);
        regular_old.is_favorite = false;
        let mut entries = vec![regular_old];
        prune_clipboard_entries(&mut entries, 500);
        assert!(entries.is_empty());
    }

    #[test]
    fn matches_query_is_case_insensitive_and_requires_all_terms() {
        let entry = text_entry("Hello 世界 from Luma", 1);
        assert!(entry.matches_query("hello"));
        assert!(entry.matches_query("HELLO 世界"));
        assert!(entry.matches_query("luma FROM"));
        assert!(!entry.matches_query("hello missing"));
        assert!(!entry.matches_query("   "));

        let file = ClipboardEntry::new_file(vec!["C:\\Docs\\Report.PDF".into()], 1);
        assert!(file.matches_query("report"));
        assert!(file.matches_query("docs pdf"));
        assert!(file.matches_query("文件"));

        let image = ClipboardEntry::new_image("images/Shot 1.png", 1);
        assert!(image.matches_query("shot"));
        assert!(image.matches_query("图片"));
    }
}
