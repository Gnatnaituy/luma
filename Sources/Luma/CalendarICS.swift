import Foundation

/// Minimal iCalendar (RFC 5545) support: export Luma events and import VEVENTs
/// (SUMMARY / DTSTART / RRULE / VALARM TRIGGER). Designed to interoperate with
/// common calendar apps without pulling in a third-party dependency.
enum CalendarICS {
    private static func utcFormatter() -> DateFormatter {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        return formatter
    }

    private static func localFormatter() -> DateFormatter {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = .current
        formatter.dateFormat = "yyyyMMdd'T'HHmmss"
        return formatter
    }

    private static func dayFormatter() -> DateFormatter {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = .current
        formatter.dateFormat = "yyyyMMdd"
        return formatter
    }

    private static func escape(_ value: String) -> String {
        value
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\r\n", with: "\\n")
            .replacingOccurrences(of: "\n", with: "\\n")
            .replacingOccurrences(of: ",", with: "\\,")
            .replacingOccurrences(of: ";", with: "\\;")
    }

    private static func unescape(_ value: String) -> String {
        var result = ""
        var iterator = value.makeIterator()
        while let character = iterator.next() {
            guard character == "\\" else {
                result.append(character)
                continue
            }
            guard let next = iterator.next() else { break }
            switch next {
            case "n", "N": result.append("\n")
            case ",", ";", "\\": result.append(next)
            default:
                result.append(next)
            }
        }
        return result
    }

    static func export(events: [LumaCalendarEvent]) -> String {
        var lines = [
            "BEGIN:VCALENDAR",
            "VERSION:2.0",
            "PRODID:-//Luma//Calendar//EN",
            "CALSCALE:GREGORIAN"
        ]
        let formatter = utcFormatter()
        for event in events {
            lines.append("BEGIN:VEVENT")
            lines.append("UID:" + event.id.uuidString.lowercased())
            lines.append("DTSTAMP:" + formatter.string(from: event.createdAt))
            lines.append("DTSTART:" + formatter.string(from: event.date))
            lines.append("SUMMARY:" + escape(event.title))
            if let recurrence = event.recurrence {
                lines.append("RRULE:FREQ=" + recurrence.icsFrequency)
            }
            if let lead = event.reminderLead {
                lines.append("BEGIN:VALARM")
                lines.append("ACTION:DISPLAY")
                lines.append("DESCRIPTION:" + escape(event.title))
                lines.append("TRIGGER:" + trigger(forMinutesBefore: lead.rawValue))
                lines.append("END:VALARM")
            }
            lines.append("END:VEVENT")
        }
        lines.append("END:VCALENDAR")
        return lines.joined(separator: "\r\n") + "\r\n"
    }

    private static func trigger(forMinutesBefore minutes: Int) -> String {
        if minutes <= 0 { return "PT0S" }
        if minutes % 1_440 == 0 { return "-P\(minutes / 1_440)D" }
        if minutes % 60 == 0 { return "-PT\(minutes / 60)H" }
        return "-PT\(minutes)M"
    }

    private static func parseDate(_ value: String) -> Date? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasSuffix("Z") {
            return utcFormatter().date(from: trimmed)
        }
        if trimmed.count == 8 {
            return dayFormatter().date(from: trimmed)
        }
        return localFormatter().date(from: trimmed)
    }

    private static func parseTriggerMinutes(_ value: String) -> Int? {
        var text = value.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !text.isEmpty else { return nil }
        if text.hasPrefix("-") { text.removeFirst() }
        if text.hasPrefix("+") { text.removeFirst() }
        if text == "PT0S" || text == "PT0M" || text == "P0D" { return 0 }
        var totalMinutes = 0
        var digits = ""
        var sawUnit = false
        for character in text {
            if character == "P" || character == "T" {
                continue
            }
            if character.isNumber {
                digits.append(character)
                continue
            }
            guard let number = Int(digits), let unit = candidateUnit(character) else { return nil }
            totalMinutes += number * unit
            digits = ""
            sawUnit = true
        }
        guard sawUnit, digits.isEmpty else { return nil }
        return totalMinutes
    }

    private static func candidateUnit(_ character: Character) -> Int? {
        switch character {
        case "W": 7 * 24 * 60
        case "D": 24 * 60
        case "H": 60
        case "M": 1
        default: nil
        }
    }

    static func importEvents(from text: String) -> [LumaCalendarEvent] {
        let normalized = text
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        var unfolded: [String] = []
        for rawLine in normalized.split(separator: "\n", omittingEmptySubsequences: false) {
            let line = String(rawLine)
            if line.hasPrefix(" ") || line.hasPrefix("\t") {
                guard !unfolded.isEmpty else { continue }
                unfolded[unfolded.count - 1] += line.dropFirst()
            } else {
                unfolded.append(line)
            }
        }

        var events: [LumaCalendarEvent] = []
        var inEvent = false
        var uid: String?
        var summary: String?
        var start: Date?
        var stamp: Date?
        var recurrence: CalendarRecurrence?
        var reminderMinutes: Int?
        let now = Date()

        func finishEvent() {
            guard let summary, let start else { return }
            let trimmed = summary.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return }
            let id = uid.flatMap { UUID(uuidString: $0) } ?? UUID()
            let lead = reminderMinutes.flatMap { CalendarReminderLead(rawValue: $0) }
            events.append(LumaCalendarEvent(
                id: id,
                title: trimmed,
                date: start,
                reminderLead: lead,
                createdAt: stamp ?? now,
                recurrence: recurrence
            ))
        }

        for line in unfolded {
            let trimmedLine = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmedLine == "BEGIN:VEVENT" {
                inEvent = true
                uid = nil
                summary = nil
                start = nil
                stamp = nil
                recurrence = nil
                reminderMinutes = nil
                continue
            }
            if trimmedLine == "END:VEVENT" {
                if inEvent { finishEvent() }
                inEvent = false
                continue
            }
            guard inEvent else { continue }
            guard let colon = trimmedLine.firstIndex(of: ":") else { continue }
            let keyPart = String(trimmedLine[..<colon])
            let value = String(trimmedLine[trimmedLine.index(after: colon)...])
            let key = keyPart.split(separator: ";").first.map(String.init)?.uppercased() ?? ""
            switch key {
            case "UID":
                uid = value.trimmingCharacters(in: .whitespacesAndNewlines)
            case "SUMMARY":
                summary = unescape(value)
            case "DTSTART":
                start = parseDate(value)
            case "DTSTAMP":
                stamp = parseDate(value)
            case "RRULE":
                for pair in value.split(separator: ";") {
                    let parts = pair.split(separator: "=", maxSplits: 1)
                    if parts.count == 2, parts[0].uppercased() == "FREQ" {
                        recurrence = CalendarRecurrence(icsFrequency: String(parts[1]))
                    }
                }
            case "TRIGGER":
                reminderMinutes = parseTriggerMinutes(value)
            default:
                break
            }
        }
        return events
    }
}
