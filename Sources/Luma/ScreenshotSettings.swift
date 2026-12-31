import AppKit
import Carbon.HIToolbox
import Foundation
import SwiftUI

enum ScreenshotCompletionAction: String, CaseIterable, Identifiable, Codable {
    case copy
    case save

    var id: String { rawValue }

    var title: String {
        switch self {
        case .copy:
            L10n.text("复制到剪贴板", "Copy to Clipboard")
        case .save:
            L10n.text("保存到文件", "Save to File")
        }
    }
}

enum ScreenshotSaveDirectory: String, CaseIterable, Identifiable, Codable {
    case desktop
    case downloads
    case lastUsed

    var id: String { rawValue }

    var title: String {
        switch self {
        case .desktop:
            L10n.text("桌面", "Desktop")
        case .downloads:
            L10n.text("下载", "Downloads")
        case .lastUsed:
            L10n.text("上次使用的文件夹", "Last Used Folder")
        }
    }
}

@MainActor
final class ScreenshotSettings: ObservableObject {
    @Published private(set) var shortcut: GlobalShortcut
    @Published private(set) var completionAction: ScreenshotCompletionAction
    @Published private(set) var saveDirectory: ScreenshotSaveDirectory
    @Published private(set) var shortcutError: String?

    var applyHandler: ((GlobalShortcut) -> Bool)?

    private let defaults: UserDefaults
    private let shortcutStorageKey = "Luma.screenshot.shortcut"
    private let completionActionStorageKey = "Luma.screenshot.completionAction"
    private let saveDirectoryStorageKey = "Luma.screenshot.saveDirectory"
    private let lastSaveDirectoryStorageKey = "Luma.screenshot.lastSaveDirectory"

    static let defaultShortcut = GlobalShortcut(
        keyCode: UInt32(kVK_ANSI_A),
        modifiers: UInt32(controlKey | shiftKey)
    )

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        if let data = defaults.data(forKey: shortcutStorageKey),
           let saved = try? JSONDecoder().decode(GlobalShortcut.self, from: data) {
            shortcut = saved
        } else {
            shortcut = Self.defaultShortcut
        }
        if let rawAction = defaults.string(forKey: completionActionStorageKey),
           let saved = ScreenshotCompletionAction(rawValue: rawAction) {
            completionAction = saved
        } else {
            completionAction = .copy
        }
        if let rawDirectory = defaults.string(forKey: saveDirectoryStorageKey),
           let saved = ScreenshotSaveDirectory(rawValue: rawDirectory) {
            saveDirectory = saved
        } else {
            saveDirectory = .downloads
        }
    }

    @discardableResult
    func bind(_ newShortcut: GlobalShortcut) -> Bool {
        guard newShortcut != shortcut else {
            shortcutError = nil
            return true
        }
        guard applyHandler?(newShortcut) ?? true else {
            shortcutError = L10n.text(
                "该快捷键已被其他应用占用，请换一个组合。",
                "That shortcut is used by another app. Choose a different combination."
            )
            return false
        }
        shortcut = newShortcut
        shortcutError = nil
        if let data = try? JSONEncoder().encode(newShortcut) {
            defaults.set(data, forKey: shortcutStorageKey)
        }
        return true
    }

    func setCompletionAction(_ action: ScreenshotCompletionAction) {
        completionAction = action
        defaults.set(action.rawValue, forKey: completionActionStorageKey)
    }

    func setSaveDirectory(_ directory: ScreenshotSaveDirectory) {
        saveDirectory = directory
        defaults.set(directory.rawValue, forKey: saveDirectoryStorageKey)
    }

    func resolvedSaveDirectoryURL(fileManager: FileManager = .default) -> URL {
        switch saveDirectory {
        case .desktop:
            return directoryURL(.desktopDirectory, fileManager: fileManager)
        case .downloads:
            return directoryURL(.downloadsDirectory, fileManager: fileManager)
        case .lastUsed:
            if let path = defaults.string(forKey: lastSaveDirectoryStorageKey),
               !path.isEmpty {
                var isDirectory: ObjCBool = false
                if fileManager.fileExists(atPath: path, isDirectory: &isDirectory),
                   isDirectory.boolValue {
                    return URL(fileURLWithPath: path, isDirectory: true)
                }
            }
            return directoryURL(.downloadsDirectory, fileManager: fileManager)
        }
    }

    func rememberSaveDirectory(_ url: URL) {
        defaults.set(url.path, forKey: lastSaveDirectoryStorageKey)
    }

    func reportRegistrationFailure() {
        shortcutError = L10n.text(
            "当前快捷键已被其他应用占用，请录入新的组合。",
            "The current shortcut is used by another app. Record a new combination."
        )
    }

    private func directoryURL(
        _ directory: FileManager.SearchPathDirectory,
        fileManager: FileManager
    ) -> URL {
        fileManager.urls(for: directory, in: .userDomainMask).first
            ?? fileManager.homeDirectoryForCurrentUser
    }
}
