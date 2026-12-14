import Foundation

/// Shared fuzzy / pinyin / typo-tolerant matcher used by the launcher, plugin
/// search, installed app index and file search.
///
/// Scores are higher-is-better. Callers add frecency bonuses on top and sort
/// descending; matching is deterministic for identical inputs.
enum SearchMatcher {
    static func normalize(_ text: String) -> String {
        text.folding(
            options: [.diacriticInsensitive, .caseInsensitive, .widthInsensitive],
            locale: .current
        )
        .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func compact(_ text: String) -> String {
        normalize(text).filter { !$0.isWhitespace }
    }

    /// Transliterated syllables for Chinese text, keeping Latin words as-is.
    static func transliteratedSyllables(_ text: String) -> [String] {
        guard let latin = text
            .applyingTransform(.mandarinToLatin, reverse: false)?
            .applyingTransform(.stripDiacritics, reverse: false) else {
            return normalize(text).split(whereSeparator: \.isWhitespace).map(String.init)
        }
        return normalize(latin).split(whereSeparator: \.isWhitespace).map(String.init)
    }

    private struct Candidate {
        let display: String
        let compact: String
        let pinyinFull: String
        let pinyinInitials: String
        let words: [String]

        init(_ text: String) {
            display = normalize(text)
            compact = normalize(text).filter { !$0.isWhitespace }
            let syllables = SearchMatcher.transliteratedSyllables(text)
            pinyinFull = syllables.joined()
            pinyinInitials = syllables.compactMap(\.first).map(String.init).joined()
            words = display.split(whereSeparator: \.isWhitespace).map(String.init)
        }
    }

    /// Returns the best score for a query against a title and optional secondary terms
    /// (keywords, bundle identifiers, file paths). Multi-word queries require every term
    /// to match at least one candidate.
    static func score(query: String, title: String, keywords: [String] = []) -> Int? {
        let terms = normalize(query).split(whereSeparator: \.isWhitespace).map(String.init)
        guard !terms.isEmpty else { return nil }
        let candidates = ([title] + keywords)
            .filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            .map(Candidate.init)
        guard !candidates.isEmpty else { return nil }

        var total = 0
        for term in terms {
            var best: Int?
            for candidate in candidates {
                if let score = match(term: term, candidate: candidate) {
                    best = max(best ?? 0, score)
                }
            }
            guard let best else { return nil }
            total += best
        }
        return total / terms.count
    }

    private static func match(term: String, candidate: Candidate) -> Int? {
        let termCompact = term.filter { !$0.isWhitespace }
        guard !termCompact.isEmpty else { return nil }

        // Exact / prefix / contains on the raw display text and pinyin forms.
        let forms: [(String, Int)] = [
            (candidate.compact, 1000),
            (candidate.pinyinFull, 850),
            (candidate.pinyinInitials, 820)
        ]
        var best: Int?
        for (form, base) in forms where !form.isEmpty {
            if form == termCompact {
                return base
            }
            if form.hasPrefix(termCompact) {
                best = max(best ?? 0, base - 30 - min(form.count - termCompact.count, 10))
            } else if form.contains(termCompact) {
                best = max(best ?? 0, base - 120)
            }
        }

        // Word prefix matching for multi-word names.
        for word in candidate.words where word.hasPrefix(termCompact) {
            best = max(best ?? 0, 720)
        }

        guard termCompact.count >= 2 else { return best }

        // Fuzzy subsequence matching (e.g. "vsc" -> "Visual Studio Code").
        if let subscore = subsequenceScore(query: termCompact, in: candidate.compact)
            ?? subsequenceScore(query: termCompact, in: candidate.pinyinFull) {
            best = max(best ?? 0, subscore)
        }

        // Single-character typo tolerance for longer queries.
        if termCompact.count >= 4 {
            let threshold = termCompact.count >= 8 ? 2 : 1
            for form in [candidate.compact, candidate.pinyinFull] where !form.isEmpty {
                let distance = boundedEditDistance(termCompact, form, limit: threshold)
                if distance <= threshold {
                    best = max(best ?? 0, 360 - distance * 60)
                }
            }
            for word in candidate.words where word.count >= 4 {
                let distance = boundedEditDistance(termCompact, word, limit: threshold)
                if distance <= threshold {
                    best = max(best ?? 0, 340 - distance * 60)
                }
            }
        }
        return best
    }

    private static func subsequenceScore(query: String, in candidate: String) -> Int? {
        guard !candidate.isEmpty else { return nil }
        let queryChars = Array(query)
        let candidateChars = Array(candidate)
        var queryIndex = 0
        var firstMatch: Int?
        var lastMatch = -1
        var gaps = 0
        for (index, char) in candidateChars.enumerated() {
            guard queryIndex < queryChars.count else { break }
            if char == queryChars[queryIndex] {
                if firstMatch == nil { firstMatch = index }
                if lastMatch >= 0 { gaps += max(0, index - lastMatch - 1) }
                lastMatch = index
                queryIndex += 1
            }
        }
        guard queryIndex == queryChars.count else { return nil }
        let span = (lastMatch - (firstMatch ?? 0) + 1)
        let score = 520 - gaps * 6 - max(0, span - queryChars.count) * 2
        return max(score, 180)
    }

    /// Levenshtein distance with a small cutoff; returns `limit + 1` once exceeded.
    static func boundedEditDistance(_ lhs: String, _ rhs: String, limit: Int) -> Int {
        let a = Array(lhs)
        let b = Array(rhs)
        if abs(a.count - b.count) > limit { return limit + 1 }
        if a.isEmpty { return min(b.count, limit + 1) }
        if b.isEmpty { return min(a.count, limit + 1) }
        var previous = Array(0...b.count)
        for i in 1...a.count {
            var current = [i] + Array(repeating: 0, count: b.count)
            var rowMin = current[0]
            for j in 1...b.count {
                let cost = a[i - 1] == b[j - 1] ? 0 : 1
                current[j] = min(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + cost
                )
                rowMin = min(rowMin, current[j])
            }
            if rowMin > limit { return limit + 1 }
            previous = current
        }
        return previous[b.count]
    }
}
