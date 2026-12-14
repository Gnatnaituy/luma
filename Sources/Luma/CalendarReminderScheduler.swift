import Foundation
import UserNotifications

/// 真实通知实现：把 `CalendarScheduledReminder` 翻译成系统通知请求。
final class SystemCalendarReminderScheduler: CalendarReminderScheduling {
    static let identifierPrefix = "luma.calendar.event."

    /// 直接运行 SwiftPM 产物（非 .app 包）时没有 bundle identity，此时通知中心不可用；
    /// 延迟到真正需要时再取，并允许整体降级为空操作。
    private lazy var center: UNUserNotificationCenter? = {
        guard Bundle.main.bundleIdentifier != nil else { return nil }
        return UNUserNotificationCenter.current()
    }()

    static func identifier(for eventID: UUID, occurrence: Date? = nil) -> String {
        let base = identifierPrefix + eventID.uuidString
        guard let occurrence else { return base }
        let milliseconds = Int64((occurrence.timeIntervalSince1970 * 1_000).rounded())
        return base + "." + String(milliseconds)
    }

    static func eventID(from identifier: String) -> UUID? {
        guard identifier.hasPrefix(identifierPrefix) else { return nil }
        let remainder = String(identifier.dropFirst(identifierPrefix.count))
        guard remainder.count >= 36 else { return nil }
        let uuidPart = String(remainder.prefix(36))
        if remainder.count > 36, !remainder.hasPrefix(uuidPart + ".") { return nil }
        return UUID(uuidString: uuidPart)
    }

    func currentStatus(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        guard let center else {
            completion(.unknown)
            return
        }
        center.getNotificationSettings { settings in
            let status = Self.status(for: settings.authorizationStatus)
            DispatchQueue.main.async { completion(status) }
        }
    }

    func requestAuthorization(_ completion: @escaping (CalendarNotificationStatus) -> Void) {
        guard let center else {
            completion(.unknown)
            return
        }
        center.requestAuthorization(options: [.alert, .sound]) { [weak self] _, _ in
            guard let self else { return }
            self.currentStatus(completion)
        }
    }

    func schedule(_ reminder: CalendarScheduledReminder) {
        guard let center else { return }
        let content = UNMutableNotificationContent()
        content.title = reminder.title
        content.subtitle = reminder.subtitle
        content.body = reminder.body
        content.sound = .default
        content.threadIdentifier = "luma.calendar"
        content.userInfo = ["eventID": reminder.eventID.uuidString]

        let calendar = Calendar(identifier: .gregorian)
        let components = calendar.dateComponents(
            [.year, .month, .day, .hour, .minute],
            from: reminder.fireDate
        )
        let trigger = UNCalendarNotificationTrigger(dateMatching: components, repeats: false)
        let request = UNNotificationRequest(
            identifier: Self.identifier(for: reminder.eventID, occurrence: reminder.occurrence),
            content: content,
            trigger: trigger
        )
        center.add(request) { error in
            if let error {
                NSLog("Luma calendar reminder scheduling failed: %@", error.localizedDescription)
            }
        }
    }

    func cancel(eventIDs: [UUID]) {
        guard let center else { return }
        let prefixes = eventIDs.map { Self.identifierPrefix + $0.uuidString }
        center.getPendingNotificationRequests { requests in
            let matching = requests.map(\.identifier).filter { identifier in
                prefixes.contains { identifier == $0 || identifier.hasPrefix($0 + ".") }
            }
            if !matching.isEmpty {
                center.removePendingNotificationRequests(withIdentifiers: matching)
            }
        }
        center.getDeliveredNotifications { notifications in
            let matching = notifications.map(\.request.identifier).filter { identifier in
                prefixes.contains { identifier == $0 || identifier.hasPrefix($0 + ".") }
            }
            if !matching.isEmpty {
                center.removeDeliveredNotifications(withIdentifiers: matching)
            }
        }
    }

    func cancelAll() {
        // Luma 目前只有日历提醒一种本地通知；以后新增通知来源时这里要改成按前缀清理。
        center?.removeAllPendingNotificationRequests()
    }

    private static func status(for status: UNAuthorizationStatus) -> CalendarNotificationStatus {
        switch status {
        case .authorized, .provisional, .ephemeral: .authorized
        case .denied: .denied
        case .notDetermined: .notDetermined
        @unknown default: .unknown
        }
    }
}

/// 通知代理：Luma 在前台时也弹横幅；点击日历通知回到日历并定位事件，
/// 点击文件传输通知在 Finder 中显示收到的文件。
enum CalendarNotificationBridge {
    @discardableResult
    static func install(
        onOpenEvent: @escaping (UUID) -> Void,
        onOpenTransfer: ((String) -> Void)? = nil
    ) -> CalendarNotificationDelegate {
        let delegate = CalendarNotificationDelegate(onOpenEvent: onOpenEvent, onOpenTransfer: onOpenTransfer)
        UNUserNotificationCenter.current().delegate = delegate
        return delegate
    }
}

final class CalendarNotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    private let onOpenEvent: (UUID) -> Void
    private let onOpenTransfer: ((String) -> Void)?

    init(onOpenEvent: @escaping (UUID) -> Void, onOpenTransfer: ((String) -> Void)? = nil) {
        self.onOpenEvent = onOpenEvent
        self.onOpenTransfer = onOpenTransfer
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound, .list])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if let eventID = SystemCalendarReminderScheduler.eventID(
            from: response.notification.request.identifier
        ) {
            onOpenEvent(eventID)
        } else if let path = response.notification.request.content.userInfo["path"] as? String,
                  !path.isEmpty {
            onOpenTransfer?(path)
        }
        completionHandler()
    }
}
