import Foundation

/// Local state files live under `~/Library/Application Support/Luma/State`.
/// Each file is a small versioned envelope: `{ "version": 1, "payload": ... }`.
enum LocalStateDirectory {
    static var defaultURL: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base
            .appendingPathComponent("Luma", isDirectory: true)
            .appendingPathComponent("State", isDirectory: true)
    }
}

/// A versioned JSON document on disk.
///
/// The payload is stored unchanged inside the envelope so existing encoders/decoders
/// keep their exact date strategies and lenient decoding rules. Unknown future
/// versions and corrupt files are reported without overwriting what is on disk.
struct VersionedJSONFile {
    static let currentVersion = 1

    enum LoadResult: Equatable {
        case missing
        case unreadable
        case unsupported(version: Int)
        case payload(Data)

        var payloadData: Data? {
            guard case .payload(let data) = self else { return nil }
            return data
        }
    }

    let fileName: String
    let directory: URL

    init(fileName: String, directory: URL = LocalStateDirectory.defaultURL) {
        self.fileName = fileName
        self.directory = directory
    }

    var url: URL {
        directory.appendingPathComponent(fileName, isDirectory: false)
    }

    func load() -> LoadResult {
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: url.path) else { return .missing }
        guard let data = try? Data(contentsOf: url),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let version = object["version"] as? Int,
              let payload = object["payload"] else {
            return .unreadable
        }
        guard version <= Self.currentVersion else {
            return .unsupported(version: version)
        }
        guard let payloadData = try? JSONSerialization.data(
            withJSONObject: payload,
            options: [.fragmentsAllowed, .sortedKeys]
        ) else {
            return .unreadable
        }
        return .payload(payloadData)
    }

    func savePayload(_ payload: Data) throws {
        let object = try JSONSerialization.jsonObject(with: payload, options: [.fragmentsAllowed])
        let envelope: [String: Any] = [
            "version": Self.currentVersion,
            "payload": object
        ]
        let data = try JSONSerialization.data(withJSONObject: envelope, options: [.sortedKeys])
        let fileManager = FileManager.default
        try fileManager.createDirectory(
            at: directory,
            withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700]
        )
        try? fileManager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
        try data.write(to: url, options: .atomic)
        try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}
