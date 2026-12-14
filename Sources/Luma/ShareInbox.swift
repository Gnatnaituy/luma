import Foundation

/// Reads the manifest staged by the macOS Share Extension (`Sources/LumaShareExtension`)
/// and cleans up the temporary session directory after the host app finishes sending.
enum ShareInbox {
    static let defaultDirectory = URL(fileURLWithPath: "/tmp/luma-share", isDirectory: true)

    struct Manifest: Codable, Equatable {
        let files: [String]
        let text: String?
    }

    struct Payload: Equatable {
        let files: [URL]
        let text: String?
    }

    static func consume(session: String, directory: URL = defaultDirectory) -> Payload? {
        guard UUID(uuidString: session) != nil else { return nil }
        let sessionDirectory = directory.appendingPathComponent(session, isDirectory: true)
        guard let data = try? Data(contentsOf: sessionDirectory.appendingPathComponent("manifest.json")),
              let manifest = try? JSONDecoder().decode(Manifest.self, from: data) else {
            return nil
        }
        let fileManager = FileManager.default
        let files = manifest.files.compactMap { relativePath -> URL? in
            let components = relativePath.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
            guard components.count >= 2,
                  components.allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." }) else {
                return nil
            }
            let url = sessionDirectory.appendingPathComponent(relativePath, isDirectory: false)
            var isDirectory: ObjCBool = false
            guard fileManager.fileExists(atPath: url.path, isDirectory: &isDirectory),
                  !isDirectory.boolValue else { return nil }
            return url
        }
        let trimmedText = manifest.text?.trimmingCharacters(in: .whitespacesAndNewlines)
        let text = (trimmedText?.isEmpty ?? true) ? nil : trimmedText
        guard !files.isEmpty || text != nil else { return nil }
        return Payload(files: files, text: text)
    }

    static func cleanup(session: String, directory: URL = defaultDirectory) {
        guard UUID(uuidString: session) != nil else { return }
        try? FileManager.default.removeItem(at: directory.appendingPathComponent(session, isDirectory: true))
    }
}
