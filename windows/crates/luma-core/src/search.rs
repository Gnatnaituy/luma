//! 启动器搜索评分：中英文不区分大小写的子串、拼音全拼/首字母、子序列模糊与少量拼写容错。
//!
//! 分数越高越好；不匹配返回 `None`。同一输入总是得到相同分数，调用方可在其上叠加最近使用
//! 等加成后排序。

use pinyin::ToPinyin;

/// 查询词/候选文本标准化：全角转半角、转小写、合并空白并去首尾空白。
pub fn normalize(text: &str) -> String {
    let mut normalized = String::with_capacity(text.len());
    let mut pending_space = false;
    for ch in text.chars() {
        let mapped = match ch {
            '\u{3000}' => ' ',
            // 全角 ASCII（！..～）→ 半角。
            '\u{FF01}'..='\u{FF5E}' => char::from_u32(ch as u32 - 0xFEE0).unwrap_or(ch),
            other => other,
        };
        for lower in mapped.to_lowercase() {
            if lower.is_whitespace() {
                pending_space = true;
            } else {
                if pending_space && !normalized.is_empty() {
                    normalized.push(' ');
                }
                pending_space = false;
                normalized.push(lower);
            }
        }
    }
    normalized
}

/// 标准化后去掉所有空白，用于连续性匹配（`"VS Code"` → `"vscode"`）。
pub fn compact(text: &str) -> String {
    normalize(text)
        .chars()
        .filter(|ch| !ch.is_whitespace())
        .collect()
}

/// 把文本转成拼音形式：
/// - `full`：中文逐字转无声调全拼、拉丁词保持原样，去掉空格后拼接（`"计算器"` → `"jisuanqi"`）；
/// - `initials`：每个中文音节与每个拉丁词取首字母（`"Visual Studio Code"` → `"vsc"`）。
fn pinyin_forms(display: &str) -> (String, String) {
    fn flush(latin: &mut String, full: &mut String, initials: &mut String) {
        if latin.is_empty() {
            return;
        }
        full.push_str(latin);
        if let Some(first) = latin.chars().next() {
            initials.push(first);
        }
        latin.clear();
    }

    let mut full = String::new();
    let mut initials = String::new();
    let mut latin = String::new();
    for ch in display.chars() {
        if let Some(pinyin) = ch.to_pinyin() {
            flush(&mut latin, &mut full, &mut initials);
            full.push_str(pinyin.plain());
            initials.push_str(pinyin.first_letter());
        } else if ch.is_alphanumeric() {
            latin.push(ch);
        } else {
            // 空白与标点把拉丁词切开；中文标点不会进入拼音形式。
            flush(&mut latin, &mut full, &mut initials);
        }
    }
    flush(&mut latin, &mut full, &mut initials);
    (full, initials)
}

struct Candidate {
    /// 去空白的原始文本。
    compact: String,
    /// 拼音全拼（含拉丁词），不含空格。
    pinyin_full: String,
    /// 拼音首字母 + 拉丁词首字母。
    pinyin_initials: String,
    /// 按空白切分的词。
    words: Vec<String>,
}

impl Candidate {
    fn new(text: &str) -> Option<Self> {
        let display = normalize(text);
        if display.is_empty() {
            return None;
        }
        let compact: String = display.chars().filter(|ch| !ch.is_whitespace()).collect();
        let words: Vec<String> = display.split_whitespace().map(str::to_string).collect();
        let (pinyin_full, pinyin_initials) = pinyin_forms(&display);
        Some(Self {
            compact,
            pinyin_full,
            pinyin_initials,
            words,
        })
    }
}

fn char_len(text: &str) -> usize {
    text.chars().count()
}

/// 子序列模糊匹配评分：查询字符按顺序出现在候选中即可；间隔与跨度越大分数越低。
/// 任一方为空或无法按序匹配时返回 `None`。分数范围 180..=520。
fn subsequence_score(query: &str, candidate: &str) -> Option<i32> {
    if query.is_empty() || candidate.is_empty() {
        return None;
    }
    let query_chars: Vec<char> = query.chars().collect();
    let mut query_index = 0usize;
    let mut first_match: Option<usize> = None;
    let mut last_match: Option<usize> = None;
    let mut gaps: usize = 0;
    for (index, ch) in candidate.chars().enumerate() {
        if query_index >= query_chars.len() {
            break;
        }
        if ch == query_chars[query_index] {
            if first_match.is_none() {
                first_match = Some(index);
            }
            if let Some(last) = last_match {
                gaps += index.saturating_sub(last + 1);
            }
            last_match = Some(index);
            query_index += 1;
        }
    }
    if query_index != query_chars.len() {
        return None;
    }
    let first = first_match?;
    let last = last_match?;
    let span = last - first + 1;
    let score = 520i32
        - (gaps.min(i32::MAX as usize) as i32) * 6
        - (span.saturating_sub(query_chars.len()).min(i32::MAX as usize) as i32) * 2;
    Some(score.max(180))
}

fn match_term(term: &str, candidate: &Candidate) -> Option<i32> {
    let term = compact(term);
    if term.is_empty() {
        return None;
    }
    let term_length = char_len(&term);
    let mut best: Option<i32> = None;
    let mut consider = |score: i32| {
        best = Some(match best {
            Some(current) => current.max(score),
            None => score,
        });
    };

    // 原文 / 拼音全拼 / 拼音首字母：精确 > 前缀 > 包含。
    let forms: [(&str, i32); 3] = [
        (&candidate.compact, 1000),
        (&candidate.pinyin_full, 850),
        (&candidate.pinyin_initials, 820),
    ];
    for (form, base) in forms {
        if form.is_empty() {
            continue;
        }
        if form == term {
            consider(base);
        } else if form.starts_with(&term) {
            let remaining = char_len(form).saturating_sub(term_length).min(10) as i32;
            consider(base - 30 - remaining);
        } else if form.contains(&term) {
            consider(base - 120);
        }
    }

    // 多词名称的单词前缀（如 "studio" 命中 "Visual Studio Code"）。
    for word in &candidate.words {
        if word.starts_with(&term) {
            consider(720);
        }
    }

    // 子序列模糊（查询至少 2 个字符）：原文与拼音全拼。
    if term_length >= 2 {
        if let Some(score) = subsequence_score(&term, &candidate.compact)
            .or_else(|| subsequence_score(&term, &candidate.pinyin_full))
        {
            consider(score);
        }
    }

    // 拼写容错：查询至少 4 个字符时允许 1 个编辑（8 个字符以上允许 2 个）。
    if term_length >= 4 {
        let threshold = if term_length >= 8 { 2 } else { 1 };
        for form in [&candidate.compact, &candidate.pinyin_full] {
            if form.is_empty() {
                continue;
            }
            let distance = bounded_edit_distance(&term, form, threshold);
            if distance <= threshold {
                consider(360 - distance as i32 * 60);
            }
        }
        for word in &candidate.words {
            if char_len(word) >= 4 {
                let distance = bounded_edit_distance(&term, word, threshold);
                if distance <= threshold {
                    consider(340 - distance as i32 * 60);
                }
            }
        }
    }

    best
}

fn score_against(query: &str, title: &str, keywords: &[&str]) -> Option<i32> {
    let terms: Vec<String> = normalize(query)
        .split_whitespace()
        .map(str::to_string)
        .collect();
    if terms.is_empty() {
        return None;
    }
    let mut candidates: Vec<Candidate> = Vec::new();
    for text in std::iter::once(title).chain(keywords.iter().copied()) {
        if let Some(candidate) = Candidate::new(text) {
            candidates.push(candidate);
        }
    }
    if candidates.is_empty() {
        return None;
    }
    let mut total: i32 = 0;
    for term in &terms {
        let mut best: Option<i32> = None;
        for candidate in &candidates {
            if let Some(score) = match_term(term, candidate) {
                best = Some(match best {
                    Some(current) => current.max(score),
                    None => score,
                });
            }
        }
        total += best?;
    }
    Some(total / terms.len() as i32)
}

/// 对单个标题评分；不匹配（或空查询/空标题）返回 `None`。分数越高越好。
///
/// 支持：不区分大小写的中英文子串、全角转半角、中文拼音全拼与首字母、英文单词首字母、
/// 子序列模糊、长词少量编辑距离容错。多个查询词必须全部命中，取各自最佳分数的平均。
pub fn search_score(query: &str, title: &str) -> Option<i32> {
    score_against(query, title, &[])
}

/// 在标题之外再对若干附加词（关键词、副标题、路径等）评分，规则同 [`search_score`]。
/// 每个查询词只要命中任一候选（标题或某个关键词）即可。
///
/// `keywords` 可传 `&["calc", "calculator"]` 或 `&vec_of_strings`。
pub fn search_score_with_keywords<S: AsRef<str>>(
    query: &str,
    title: &str,
    keywords: &[S],
) -> Option<i32> {
    let borrowed: Vec<&str> = keywords.iter().map(AsRef::as_ref).collect();
    score_against(query, title, &borrowed)
}

/// 带提前退出上限的 Levenshtein 编辑距离（按 Unicode 字符计）。
/// 一旦确定距离超过 `limit`，返回 `limit + 1`。
pub fn bounded_edit_distance(lhs: &str, rhs: &str, limit: usize) -> usize {
    let overflow = limit.saturating_add(1);
    let a: Vec<char> = lhs.chars().collect();
    let b: Vec<char> = rhs.chars().collect();
    if a.len().abs_diff(b.len()) > limit {
        return overflow;
    }
    if a.is_empty() {
        return b.len().min(overflow);
    }
    if b.is_empty() {
        return a.len().min(overflow);
    }
    let mut previous: Vec<usize> = (0..=b.len()).collect();
    let mut current = vec![0usize; b.len() + 1];
    for i in 1..=a.len() {
        current[0] = i;
        let mut row_min = current[0];
        for j in 1..=b.len() {
            let cost = usize::from(a[i - 1] != b[j - 1]);
            current[j] = (previous[j] + 1)
                .min(current[j - 1] + 1)
                .min(previous[j - 1] + cost);
            row_min = row_min.min(current[j]);
        }
        if row_min > limit {
            return overflow;
        }
        std::mem::swap(&mut previous, &mut current);
    }
    previous[b.len()].min(overflow)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_handles_case_width_and_whitespace() {
        assert_eq!(normalize("  Hello   World  "), "hello world");
        assert_eq!(normalize("LUMA\tWindows\n"), "luma windows");
        assert_eq!(normalize("ＬＵＭＡ　２０２６"), "luma 2026");
        assert_eq!(normalize("计算器"), "计算器");
        assert_eq!(compact("VS Code"), "vscode");
        assert_eq!(compact("  ＶＳ　Ｃｏｄｅ "), "vscode");
        assert_eq!(normalize(""), "");
    }

    #[test]
    fn english_exact_prefix_contains_and_case_insensitive() {
        assert_eq!(search_score("calculator", "Calculator"), Some(1000));
        assert_eq!(search_score("CALCULATOR", "Calculator"), Some(1000));
        assert_eq!(search_score("Calculator", "calculator"), Some(1000));
        assert_eq!(search_score("calc", "Calculator"), Some(964));
        assert_eq!(search_score("c", "Calculator"), Some(961));
        assert_eq!(search_score("ulator", "Calculator"), Some(880));
        assert_eq!(search_score("lator", "Calculator"), Some(880));
        // 多词标题：单词前缀、整串前缀与包含。
        assert_eq!(search_score("visual", "Visual Studio Code"), Some(960));
        assert_eq!(search_score("studio", "Visual Studio Code"), Some(880));
        assert_eq!(search_score("code", "Visual Studio Code"), Some(880));
        // 两个查询词分别取最佳分后求平均：(960 + 880) / 2 = 920。
        assert_eq!(search_score("visual studio", "Visual Studio Code"), Some(920));
        // 去空格后的整串前缀：visualstudio（12 个字符）之后还剩 4 个字符（code）。
        assert_eq!(search_score("visualstudio", "Visual Studio Code"), Some(966));
        assert_eq!(search_score("", "Calculator"), None);
        assert_eq!(search_score("   ", "Calculator"), None);
        assert_eq!(search_score("calc", ""), None);
        assert_eq!(search_score("calc", "   "), None);
        assert_eq!(search_score("zzz", "Calculator"), None);
    }

    #[test]
    fn chinese_substring_and_pinyin_scores() {
        assert_eq!(search_score("计算器", "计算器"), Some(1000));
        assert_eq!(search_score("计算", "计算器"), Some(969));
        assert_eq!(search_score("算器", "计算器"), Some(880));
        assert_eq!(search_score("jsq", "计算器"), Some(820));
        assert_eq!(search_score("JSQ", "计算器"), Some(820));
        assert_eq!(search_score("jisuanqi", "计算器"), Some(850));
        assert_eq!(search_score("jisuan", "计算器"), Some(818));
        assert_eq!(search_score("sq", "计算器"), Some(700));
        assert_eq!(search_score("计算器", "计算"), None);
        assert_eq!(search_score("calculator", "计算器"), None);
        // 中英混合标题：原文与英文关键词。
        assert_eq!(search_score("luma", "Luma 计算器"), Some(967));
        assert!(search_score("jsq", "Luma 计算器").is_some());
        assert!(search_score("luma jsq", "Luma 计算器").is_some());
        // 两个词分别取最佳分后求平均："luma" 前缀 967、"计算器" 包含 880 → 923。
        assert_eq!(search_score("LUMA 计算器", "luma 计算器"), Some(923));
    }

    #[test]
    fn english_initials_and_fuzzy_subsequence() {
        assert_eq!(search_score("vsc", "Visual Studio Code"), Some(820));
        assert_eq!(search_score("VSC", "Visual Studio Code"), Some(820));
        // 子序列：v s t d 按顺序出现在 "visualstudiocode"。
        let fuzzy = search_score("vstd", "Visual Studio Code").unwrap();
        assert!((180..520).contains(&fuzzy), "fuzzy score {fuzzy}");
        // 首字母前缀：vscode 不是 "vsc" 的前缀，但以子序列方式命中。
        let vscode = search_score("vscode", "Visual Studio Code").unwrap();
        assert!(vscode > 0 && vscode < 820, "vscode score {vscode}");
        assert_eq!(search_score("xqz", "Visual Studio Code"), None);
        // 两字符起才启用子序列，单字符仍按精确/前缀/包含处理。
        assert_eq!(search_score("v", "Visual Studio Code"), Some(960));
    }

    #[test]
    fn multi_word_queries_require_every_term() {
        let title = "Visual Studio Code";
        let visual = search_score("visual", title).unwrap();
        let code = search_score("code", title).unwrap();
        assert_eq!(
            search_score("visual code", title),
            Some((visual + code) / 2)
        );
        assert_eq!(search_score("code   visual", title), Some((visual + code) / 2));
        assert_eq!(search_score("visual missing", title), None);
        assert_eq!(search_score("visual code extra", title), None);
        // 中文多词同样要求全部命中。
        assert!(search_score("计算 器", "计算器").is_some());
        assert!(search_score("计算 不存在", "计算器").is_none());
    }

    #[test]
    fn typo_tolerance_for_longer_queries() {
        // 10 个字符允许 1 个编辑。
        assert_eq!(search_score("calculater", "Calculator"), Some(300));
        assert_eq!(search_score("calculatorr", "Calculator"), Some(300));
        // 子序列模糊命中优先于拼写容错（"calclator" 的字母按序出现在 calculator 中）。
        let fuzzy = search_score("calclator", "Calculator").unwrap();
        assert!(fuzzy >= 500, "fuzzy score {fuzzy}");
        // 8 个字符以上允许 2 个编辑："calcularo" 与 "calculator" 距离 2 且不是子序列 → 360 - 2*60。
        assert_eq!(search_score("calcularo", "Calculator"), Some(240));
        // 10 个字符允许 2 个编辑（交换相邻字符按 2 次编辑计）。
        let swapped = search_score("claculator", "Calculator").unwrap();
        assert!(swapped > 180 && swapped < 300, "swapped score {swapped}");
        // 短查询不做编辑距离容错（"clac" 无法子序列命中 "calculator"）。
        assert_eq!(search_score("clac", "Calculator"), None);
        // 完全无关的长词不命中。
        assert_eq!(search_score("keyboard", "Calculator"), None);
        // 关键词里的拼写容错同样生效。
        assert_eq!(
            search_score_with_keywords("calculater", "Unrelated", &["Calculator"]),
            Some(300)
        );
    }

    #[test]
    fn keywords_broaden_matching() {
        let title = "Visual Studio Code";
        assert_eq!(
            search_score_with_keywords("editor", title, &["editor", "vscode"]),
            Some(1000)
        );
        assert_eq!(
            search_score_with_keywords("vscode", title, &["editor", "vscode"]),
            Some(1000)
        );
        assert_eq!(
            search_score_with_keywords("microsoft", title, &["Microsoft", "editor"]),
            Some(1000)
        );
        assert_eq!(
            search_score_with_keywords("microsoft", title, &["editor"]),
            None
        );
        // 关键词可以补足标题里没有的拼音。
        assert_eq!(
            search_score_with_keywords("jsq", "Notes", &["计算器"]),
            Some(820)
        );
        assert_eq!(
            search_score_with_keywords("jisuanqi", "Notes", &["计算器"]),
            Some(850)
        );
        // String 切片也可直接传入。
        let words: Vec<String> = vec!["editor".into(), "vscode".into()];
        assert_eq!(
            search_score_with_keywords("editor", title, &words),
            Some(1000)
        );
        // 标题为空但关键词命中。
        assert_eq!(
            search_score_with_keywords("editor", "", &["editor"]),
            Some(1000)
        );
        assert_eq!(search_score_with_keywords("editor", "", &[] as &[&str]), None);
        // 所有候选为空。
        assert_eq!(
            search_score_with_keywords("editor", "  ", &["  "]),
            None
        );
        // 多词可以分别命中标题和关键词。
        let editor = search_score_with_keywords("editor", title, &["editor"]).unwrap();
        let code = search_score("code", title).unwrap();
        assert_eq!(
            search_score_with_keywords("editor code", title, &["editor"]),
            Some((editor + code) / 2)
        );
    }

    #[test]
    fn score_ordering_is_sensible() {
        let exact = search_score("calculator", "Calculator").unwrap();
        let prefix = search_score("calc", "Calculator").unwrap();
        let contains = search_score("ulator", "Calculator").unwrap();
        let typo = search_score("calculater", "Calculator").unwrap();
        assert!(exact > prefix, "{exact} > {prefix}");
        assert!(prefix > contains, "{prefix} > {contains}");
        assert!(contains > typo, "{contains} > {typo}");

        let pinyin_exact = search_score("jsq", "计算器").unwrap();
        let pinyin_contains = search_score("sq", "计算器").unwrap();
        let raw_exact = search_score("计算器", "计算器").unwrap();
        assert!(raw_exact > pinyin_exact);
        assert!(pinyin_exact > pinyin_contains);
    }

    #[test]
    fn scoring_is_deterministic_and_handles_unicode() {
        for _ in 0..3 {
            assert_eq!(search_score("jsq", "计算器"), Some(820));
            assert_eq!(
                search_score_with_keywords("luma", "Luma 🚀 启动器", &["launcher"]),
                search_score_with_keywords("luma", "Luma 🚀 启动器", &["launcher"])
            );
        }
        // 表情/标点不会让匹配 panic；原文包含仍可命中。
        assert!(search_score("🚀", "Luma 🚀 启动器").is_some());
        assert!(search_score("luma", "Luma 🚀 启动器").is_some());
        assert!(search_score("qi", "Luma 🚀 启动器").is_some());
    }

    #[test]
    fn edit_distance_matches_reference() {
        assert_eq!(bounded_edit_distance("kitten", "sitting", 3), 3);
        assert_eq!(bounded_edit_distance("kitten", "sitting", 2), 3);
        assert_eq!(bounded_edit_distance("same", "same", 0), 0);
        assert_eq!(bounded_edit_distance("", "", 0), 0);
        assert_eq!(bounded_edit_distance("", "abc", 5), 3);
        assert_eq!(bounded_edit_distance("abc", "", 5), 3);
        assert_eq!(bounded_edit_distance("abc", "abcdef", 2), 3);
        assert_eq!(bounded_edit_distance("abc", "abcdef", 3), 3);
        assert_eq!(bounded_edit_distance("kitten", "sitting", 0), 1);
        // 按 Unicode 字符计数，不是字节。
        assert_eq!(bounded_edit_distance("计算器", "计算器", 0), 0);
        assert_eq!(bounded_edit_distance("计算器", "计算机", 1), 1);
        assert_eq!(bounded_edit_distance("计算器", "计算", 1), 1);
        assert_eq!(bounded_edit_distance("计算器", "计算", 0), 1);
    }
}
