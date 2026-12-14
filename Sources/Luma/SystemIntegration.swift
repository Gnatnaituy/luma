import AppKit
import Foundation

/// Commands accepted through the `luma://` URL scheme.
///
/// Examples:
/// - `luma://translate?text=hello`
/// - `luma://send?text=hello`
/// - `luma://plugin?name=calendar`
/// - `luma://share?session=<uuid>` (staged content from the macOS Share Extension)
enum LumaURLCommand: Equatable {
    case translate(text: String)
    case send(text: String)
    case openPlugin(Plugin)
    case shareInbox(session: String)

    static func parse(_ url: URL) -> LumaURLCommand? {
        guard url.scheme?.lowercased() == "luma" else { return nil }
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let action = (url.host ?? "").lowercased()
        var query: [String: String] = [:]
        for item in components?.queryItems ?? [] {
            guard query[item.name] == nil, let value = item.value else { continue }
            query[item.name] = value
        }
        switch action {
        case "translate":
            guard let text = query["text"], !text.isEmpty else { return nil }
            return .translate(text: text)
        case "send":
            guard let text = query["text"], !text.isEmpty else { return nil }
            return .send(text: text)
        case "plugin":
            guard let name = query["name"], let plugin = Plugin(rawValue: name) else { return nil }
            return .openPlugin(plugin)
        case "share":
            guard let session = query["session"], UUID(uuidString: session) != nil else { return nil }
            return .shareInbox(session: session)
        default:
            return nil
        }
    }
}

/// Provides entries in other apps' Services menus.
///
/// The methods match the `NSMessage` values declared in Info.plist:
/// `sendToPhone` (text / files) and `translateWithLuma` (text).
final class LumaServiceProvider: NSObject {
    var onSend: (([URL], String?) -> Void)?
    var onTranslate: ((String) -> Void)?

    @objc func sendToPhone(
        _ pasteboard: NSPasteboard,
        userData: String,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        let urls = (pasteboard.readObjects(
            forClasses: [NSURL.self],
            options: [.urlReadingFileURLsOnly: true]
        ) as? [URL]) ?? []
        let existingFiles = urls.filter { FileManager.default.fileExists(atPath: $0.path) }
        let text = pasteboard.string(forType: .string)
        guard !existingFiles.isEmpty || !(text ?? "").isEmpty else {
            error.pointee = L10n.text("没有可发送的内容", "Nothing to send") as NSString
            return
        }
        onSend?(existingFiles, text)
    }

    @objc func translateWithLuma(
        _ pasteboard: NSPasteboard,
        userData: String,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        guard let text = pasteboard.string(forType: .string),
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            error.pointee = L10n.text("没有可翻译的文本", "No text to translate") as NSString
            return
        }
        onTranslate?(text)
    }
}
