import Carbon.HIToolbox
import Foundation
import Testing

@testable import Luma

private func screenshotTestDefaults() -> (UserDefaults, String) {
    let suite = "app.luma.screenshot-tests." + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defaults.removePersistentDomain(forName: suite)
    return (defaults, suite)
}

@MainActor
@Test
func screenshotSettingsDefaults() throws {
    let (defaults, suite) = screenshotTestDefaults()
    defer { defaults.removePersistentDomain(forName: suite) }

    let settings = ScreenshotSettings(defaults: defaults)
    try #expect(
        settings.shortcut == GlobalShortcut(
            keyCode: UInt32(kVK_ANSI_A),
            modifiers: UInt32(controlKey | shiftKey)
        ),
        "default screenshot shortcut is control-shift-A"
    )
    try #expect(settings.shortcut.displayString == "⌃⇧A", "default shortcut display")
    try #expect(settings.completionAction == .copy, "default completion action is copy")
    try #expect(settings.saveDirectory == .downloads, "default save directory is downloads")
    try #expect(settings.shortcutError == nil, "no error initially")
    try #expect(
        ScreenshotCompletionAction.allCases.map(\.title).allSatisfy { !$0.isEmpty }
            && ScreenshotSaveDirectory.allCases.map(\.title).allSatisfy { !$0.isEmpty },
        "every option has a title"
    )
}

@MainActor
@Test
func screenshotSettingsPersistenceReload() throws {
    let (defaults, suite) = screenshotTestDefaults()
    defer { defaults.removePersistentDomain(forName: suite) }

    let settings = ScreenshotSettings(defaults: defaults)
    let customShortcut = GlobalShortcut(
        keyCode: UInt32(kVK_ANSI_S),
        modifiers: UInt32(cmdKey | shiftKey)
    )
    try #expect(settings.bind(customShortcut), "bind succeeds without apply handler")
    settings.setCompletionAction(.save)
    settings.setSaveDirectory(.desktop)

    let reloaded = ScreenshotSettings(defaults: defaults)
    try #expect(reloaded.shortcut == customShortcut, "shortcut persists")
    try #expect(reloaded.completionAction == .save, "completion action persists")
    try #expect(reloaded.saveDirectory == .desktop, "save directory persists")
    try #expect(reloaded.shortcutError == nil, "error is not persisted")

    // Invalid or corrupt stored values fall back to defaults.
    defaults.set(Data("not json".utf8), forKey: "Luma.screenshot.shortcut")
    defaults.set("bogus", forKey: "Luma.screenshot.completionAction")
    defaults.set("bogus", forKey: "Luma.screenshot.saveDirectory")
    let fallback = ScreenshotSettings(defaults: defaults)
    try #expect(fallback.shortcut == ScreenshotSettings.defaultShortcut, "corrupt shortcut falls back")
    try #expect(fallback.completionAction == .copy, "corrupt action falls back")
    try #expect(fallback.saveDirectory == .downloads, "corrupt directory falls back")
}

@MainActor
@Test
func screenshotSettingsBindSuccessAndFailure() throws {
    let (defaults, suite) = screenshotTestDefaults()
    defer { defaults.removePersistentDomain(forName: suite) }

    let settings = ScreenshotSettings(defaults: defaults)
    let original = settings.shortcut
    let rejected = GlobalShortcut(
        keyCode: UInt32(kVK_ANSI_B),
        modifiers: UInt32(cmdKey | shiftKey)
    )

    settings.applyHandler = { _ in false }
    try #expect(!settings.bind(rejected), "rejected bind returns false")
    try #expect(settings.shortcut == original, "rejected bind keeps old shortcut")
    try #expect(settings.shortcutError != nil, "rejected bind reports an error")
    try #expect(
        defaults.data(forKey: "Luma.screenshot.shortcut") == nil,
        "rejected bind does not persist"
    )

    settings.applyHandler = { _ in true }
    try #expect(settings.bind(rejected), "accepted bind returns true")
    try #expect(settings.shortcut == rejected, "accepted bind updates shortcut")
    try #expect(settings.shortcutError == nil, "accepted bind clears error")
    let stored = try JSONDecoder().decode(
        GlobalShortcut.self,
        from: try #require(defaults.data(forKey: "Luma.screenshot.shortcut"))
    )
    try #expect(stored == rejected, "accepted bind persists JSON shortcut")

    let second = GlobalShortcut(
        keyCode: UInt32(kVK_ANSI_C),
        modifiers: UInt32(cmdKey | shiftKey)
    )
    settings.applyHandler = { _ in false }
    try #expect(!settings.bind(second), "second rejected bind fails")
    try #expect(settings.shortcut == rejected, "second rejected bind keeps accepted shortcut")
    try #expect(settings.shortcutError != nil, "second rejected bind sets error again")

    settings.reportRegistrationFailure()
    try #expect(settings.shortcutError != nil, "registration failure reports an error")
}

@MainActor
@Test
func screenshotSettingsSaveDirectoryResolution() throws {
    let (defaults, suite) = screenshotTestDefaults()
    defer { defaults.removePersistentDomain(forName: suite) }

    let settings = ScreenshotSettings(defaults: defaults)
    let fileManager = FileManager.default
    let desktop = try #require(
        fileManager.urls(for: .desktopDirectory, in: .userDomainMask).first
    )
    let downloads = try #require(
        fileManager.urls(for: .downloadsDirectory, in: .userDomainMask).first
    )

    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager) == downloads,
        "defaults to downloads"
    )

    settings.setSaveDirectory(.desktop)
    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == desktop.standardizedFileURL,
        "desktop resolves to desktop directory"
    )

    settings.setSaveDirectory(.downloads)
    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == downloads.standardizedFileURL,
        "downloads resolves to downloads directory"
    )

    settings.setSaveDirectory(.lastUsed)
    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == downloads.standardizedFileURL,
        "lastUsed falls back to downloads when nothing is remembered"
    )

    let tempRoot = fileManager.temporaryDirectory
        .appendingPathComponent("LumaScreenshotTests-" + UUID().uuidString, isDirectory: true)
    try fileManager.createDirectory(at: tempRoot, withIntermediateDirectories: true)
    defer { try? fileManager.removeItem(at: tempRoot) }

    settings.rememberSaveDirectory(tempRoot)
    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == tempRoot.standardizedFileURL,
        "lastUsed resolves to remembered existing directory"
    )
    try #expect(
        defaults.string(forKey: "Luma.screenshot.lastSaveDirectory") == tempRoot.path,
        "remembered directory is persisted"
    )

    // Reload keeps the remembered directory.
    let reloaded = ScreenshotSettings(defaults: defaults)
    try #expect(
        reloaded.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == tempRoot.standardizedFileURL,
        "remembered directory survives reload"
    )

    // Removed directory falls back to downloads.
    try fileManager.removeItem(at: tempRoot)
    try #expect(
        settings.resolvedSaveDirectoryURL(fileManager: fileManager).standardizedFileURL == downloads.standardizedFileURL,
        "missing remembered directory falls back to downloads"
    )
}

@MainActor
@Test
func screenshotSettingsOnlyWriteTheirOwnKeys() throws {
    let (defaults, suite) = screenshotTestDefaults()
    defer { defaults.removePersistentDomain(forName: suite) }

    let settings = ScreenshotSettings(defaults: defaults)
    let shortcut = GlobalShortcut(
        keyCode: UInt32(kVK_ANSI_D),
        modifiers: UInt32(cmdKey | shiftKey)
    )
    settings.bind(shortcut)
    settings.setCompletionAction(.save)
    settings.setSaveDirectory(.lastUsed)
    settings.rememberSaveDirectory(URL(fileURLWithPath: "/tmp/LumaScreenshotTestDir", isDirectory: true))

    let keys = Set(defaults.persistentDomain(forName: suite)?.keys.map { $0 } ?? [])
    try #expect(
        keys == [
            "Luma.screenshot.shortcut",
            "Luma.screenshot.completionAction",
            "Luma.screenshot.saveDirectory",
            "Luma.screenshot.lastSaveDirectory"
        ],
        "settings only write the four documented keys"
    )
}
