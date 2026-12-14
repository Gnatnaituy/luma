import AppKit
import UniformTypeIdentifiers

/// macOS Share Extension entry point.
///
/// Shows up in Finder's Share menu (and other apps' share sheets). It stages
/// shared files/text inside `/tmp/luma-share/<session>/`, writes a manifest and
/// opens `luma://share?session=<session>` so the host Luma app can transfer
/// them to the paired Android device. The extension itself never talks to the
/// network or reads Luma's pairing secrets.
final class ShareViewController: NSViewController {
    private struct Manifest: Codable {
        let files: [String]
        let text: String?
    }

    private static let inboxRoot = URL(fileURLWithPath: "/tmp/luma-share", isDirectory: true)

    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: 1, height: 1))
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        handleSharedItems()
    }

    private func handleSharedItems() {
        guard let items = extensionContext?.inputItems as? [NSExtensionItem], !items.isEmpty else {
            completeRequest()
            return
        }

        let session = UUID().uuidString.lowercased()
        let sessionDirectory = Self.inboxRoot.appendingPathComponent(session, isDirectory: true)
        do {
            try FileManager.default.createDirectory(
                at: sessionDirectory,
                withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700]
            )
        } catch {
            completeRequest()
            return
        }

        let group = DispatchGroup()
        let lock = NSLock()
        var texts: [String] = []
        var seenTexts = Set<String>()
        var stagedFiles: [(order: Int, relativePath: String)] = []
        var nextIndex = 0

        func appendText(_ value: String) {
            let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return }
            lock.lock()
            defer { lock.unlock() }
            if seenTexts.insert(text).inserted {
                texts.append(text)
            }
        }

        func reserveIndex() -> Int {
            lock.lock()
            defer { lock.unlock() }
            let index = nextIndex
            nextIndex += 1
            return index
        }

        func recordStaged(order: Int, relativePath: String) {
            lock.lock()
            stagedFiles.append((order, relativePath))
            lock.unlock()
        }

        func stageFile(_ sourceURL: URL) {
            guard sourceURL.isFileURL else { return }
            let hasScope = sourceURL.startAccessingSecurityScopedResource()
            defer {
                if hasScope { sourceURL.stopAccessingSecurityScopedResource() }
            }
            let values = try? sourceURL.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey])
            guard values?.isRegularFile == true || values?.isDirectory == nil else { return }
            guard values?.isDirectory != true,
                  FileManager.default.isReadableFile(atPath: sourceURL.path) else { return }

            let order = reserveIndex()
            let directory = sessionDirectory.appendingPathComponent(String(order), isDirectory: true)
            let fileName = Self.sanitizedFileName(sourceURL.lastPathComponent)
            let destination = directory.appendingPathComponent(fileName, isDirectory: false)
            do {
                try FileManager.default.createDirectory(
                    at: directory,
                    withIntermediateDirectories: true,
                    attributes: [.posixPermissions: 0o700]
                )
                try FileManager.default.copyItem(at: sourceURL, to: destination)
                try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: destination.path)
                recordStaged(order: order, relativePath: "\(order)/\(fileName)")
            } catch {
                // Skip files that disappear or cannot be copied; the host app
                // will tell the user when nothing could be staged.
            }
        }

        for item in items {
            if let attributed = item.attributedContentText?.string {
                appendText(attributed)
            }
            for provider in item.attachments ?? [] {
                if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
                    group.enter()
                    provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                        defer { group.leave() }
                        if let url = Self.url(from: item) {
                            stageFile(url)
                        }
                    }
                } else if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                    group.enter()
                    provider.loadItem(forTypeIdentifier: UTType.url.identifier, options: nil) { item, _ in
                        defer { group.leave() }
                        if let url = Self.url(from: item) {
                            if url.isFileURL {
                                stageFile(url)
                            } else {
                                appendText(url.absoluteString)
                            }
                        }
                    }
                } else if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
                    group.enter()
                    provider.loadItem(forTypeIdentifier: UTType.plainText.identifier, options: nil) { item, _ in
                        defer { group.leave() }
                        if let text = Self.text(from: item) {
                            appendText(text)
                        }
                    }
                } else if let typeIdentifier = provider.registeredTypeIdentifiers.first {
                    group.enter()
                    provider.loadFileRepresentation(forTypeIdentifier: typeIdentifier) { url, _ in
                        defer { group.leave() }
                        if let url {
                            stageFile(url)
                        }
                    }
                }
            }
        }

        group.notify(queue: .main) { [weak self] in
            guard let self else { return }
            lock.lock()
            let orderedFiles = stagedFiles.sorted { $0.order < $1.order }.map(\.relativePath)
            let combinedText = texts.isEmpty ? nil : texts.joined(separator: "\n\n")
            lock.unlock()

            guard !orderedFiles.isEmpty || combinedText != nil else {
                try? FileManager.default.removeItem(at: sessionDirectory)
                self.completeRequest()
                return
            }

            let manifest = Manifest(files: orderedFiles, text: combinedText)
            do {
                let data = try JSONEncoder().encode(manifest)
                try data.write(
                    to: sessionDirectory.appendingPathComponent("manifest.json", isDirectory: false),
                    options: .atomic
                )
            } catch {
                try? FileManager.default.removeItem(at: sessionDirectory)
                self.completeRequest()
                return
            }

            if let url = URL(string: "luma://share?session=\(session)") {
                NSWorkspace.shared.open(url)
            }
            self.completeRequest()
        }
    }

    private func completeRequest() {
        extensionContext?.completeRequest(returningItems: [], completionHandler: nil)
    }

    private static func sanitizedFileName(_ raw: String) -> String {
        let trimmed = raw
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let value = trimmed.isEmpty ? "file" : String(trimmed.prefix(180))
        return value == "." || value == ".." ? "file" : value
    }

    private static func url(from value: Any?) -> URL? {
        if let url = value as? URL { return url }
        if let url = value as? NSURL { return url as URL }
        if let data = value as? Data { return URL(dataRepresentation: data, relativeTo: nil) }
        if let string = value as? String { return URL(string: string) ?? URL(fileURLWithPath: string) }
        return nil
    }

    private static func text(from value: Any?) -> String? {
        if let string = value as? String { return string }
        if let string = value as? NSString { return string as String }
        if let attributed = value as? NSAttributedString { return attributed.string }
        if let data = value as? Data { return String(data: data, encoding: .utf8) }
        return nil
    }
}
