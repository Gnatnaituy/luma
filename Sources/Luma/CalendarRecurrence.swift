import Foundation

/// Optional repeat rule for a calendar event. `nil` means a one-off event.
/// The raw values are part of the LAN sync protocol (`calendar.events` payload).
enum CalendarRecurrence: String, CaseIterable, Identifiable, Codable {
    case daily
    case weekly
    case monthly
    case yearly

    var id: String { rawValue }

    var title: String {
        switch self {
        case .daily: L10n.text("每天", "Daily")
        case .weekly: L10n.text("每周", "Weekly")
        case .monthly: L10n.text("每月", "Monthly")
        case .yearly: L10n.text("每年", "Yearly")
        }
    }

    var icsFrequency: String {
        switch self {
        case .daily: "DAILY"
        case .weekly: "WEEKLY"
        case .monthly: "MONTHLY"
        case .yearly: "YEARLY"
        }
    }

    init?(icsFrequency value: String) {
        switch value.uppercased() {
        case "DAILY": self = .daily
        case "WEEKLY": self = .weekly
        case "MONTHLY": self = .monthly
        case "YEARLY": self = .yearly
        default: return nil
        }
    }
}

extension LumaCalendarEvent {
    private static func gregorianCalendar(_ calendar: Calendar) -> Calendar {
        var value = calendar
        value.timeZone = calendar.timeZone
        return value
    }

    /// The occurrence date of this event on `day`, or nil when the series does not
    /// land on that day. For one-off events only the event's own day matches.
    func occurrenceDate(on day: Date, calendar: Calendar = .current) -> Date? {
        let target = calendar.startOfDay(for: day)
        let anchor = calendar.startOfDay(for: date)
        guard target >= anchor else { return nil }

        func combined(_ dayStart: Date) -> Date? {
            var dayComponents = calendar.dateComponents([.year, .month, .day], from: dayStart)
            let time = calendar.dateComponents([.hour, .minute, .second], from: date)
            dayComponents.hour = time.hour
            dayComponents.minute = time.minute
            dayComponents.second = time.second
            return calendar.date(from: dayComponents)
        }

        guard let recurrence else {
            return target == anchor ? date : nil
        }
        switch recurrence {
        case .daily:
            let dayDelta = calendar.dateComponents([.day], from: anchor, to: target).day ?? -1
            return dayDelta >= 0 ? combined(target) : nil
        case .weekly:
            let dayDelta = calendar.dateComponents([.day], from: anchor, to: target).day ?? -1
            return dayDelta >= 0 && dayDelta % 7 == 0 ? combined(target) : nil
        case .monthly:
            let anchorDay = calendar.component(.day, from: anchor)
            let targetDay = calendar.component(.day, from: target)
            guard anchorDay == targetDay else { return nil }
            let monthDelta = (calendar.component(.year, from: target) - calendar.component(.year, from: anchor)) * 12
                + calendar.component(.month, from: target) - calendar.component(.month, from: anchor)
            return monthDelta >= 0 ? combined(target) : nil
        case .yearly:
            let anchorComponents = calendar.dateComponents([.month, .day], from: anchor)
            let targetComponents = calendar.dateComponents([.month, .day], from: target)
            guard anchorComponents.month == targetComponents.month,
                  anchorComponents.day == targetComponents.day else { return nil }
            return combined(target)
        }
    }

    func occurs(on day: Date, calendar: Calendar = .current) -> Bool {
        occurrenceDate(on: day, calendar: calendar) != nil
    }

    /// Future occurrences strictly after `reference`, in chronological order.
    func upcomingOccurrences(
        after reference: Date,
        limit: Int,
        calendar: Calendar = .current
    ) -> [Date] {
        guard limit > 0 else { return [] }
        guard let recurrence else {
            return date > reference ? [date] : []
        }
        let anchor = date
        let anchorDay = calendar.startOfDay(for: anchor)
        let referenceDay = calendar.startOfDay(for: reference)
        var results: [Date] = []

        func appendIfNeeded(_ candidate: Date?) {
            guard let candidate, candidate > reference, results.count < limit else { return }
            results.append(candidate)
        }

        switch recurrence {
        case .daily:
            let delta = calendar.dateComponents([.day], from: anchorDay, to: referenceDay).day ?? 0
            let start = max(0, delta - 1)
            var index = start
            while results.count < limit && index < start + limit + 3 {
                appendIfNeeded(calendar.date(byAdding: .day, value: index, to: anchor))
                index += 1
            }
        case .weekly:
            let delta = calendar.dateComponents([.day], from: anchorDay, to: referenceDay).day ?? 0
            let start = max(0, delta / 7 - 1)
            var index = start
            while results.count < limit && index < start + limit + 3 {
                appendIfNeeded(calendar.date(byAdding: .day, value: index * 7, to: anchor))
                index += 1
            }
        case .monthly:
            let anchorDayNumber = calendar.component(.day, from: anchor)
            let monthDelta = (calendar.component(.year, from: referenceDay) - calendar.component(.year, from: anchor)) * 12
                + calendar.component(.month, from: referenceDay) - calendar.component(.month, from: anchor)
            let start = max(0, monthDelta - 1)
            var index = start
            while results.count < limit && index < start + limit + 12 {
                if let candidate = calendar.date(byAdding: .month, value: index, to: anchor),
                   calendar.component(.day, from: candidate) == anchorDayNumber {
                    appendIfNeeded(candidate)
                }
                index += 1
            }
        case .yearly:
            let anchorComponents = calendar.dateComponents([.month, .day], from: anchor)
            let yearDelta = calendar.component(.year, from: referenceDay) - calendar.component(.year, from: anchor)
            let start = max(0, yearDelta - 1)
            var index = start
            while results.count < limit && index < start + limit + 4 {
                if let candidate = calendar.date(byAdding: .year, value: index, to: anchor) {
                    let components = calendar.dateComponents([.month, .day], from: candidate)
                    if components.month == anchorComponents.month,
                       components.day == anchorComponents.day {
                        appendIfNeeded(candidate)
                    }
                }
                index += 1
            }
        }
        return results
    }
}
