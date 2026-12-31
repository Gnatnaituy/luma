import AppKit
import SwiftUI
import UniformTypeIdentifiers

@MainActor
final class ScreenshotEditorController: NSObject, NSWindowDelegate {
    private let model: ScreenshotEditorModel
    private let settings: ScreenshotSettings
    private let clipboard: ClipboardMonitor
    private let handle = AnnotationCanvasHandle()
    private let anchorScreen: NSScreen?
    private let onClose: () -> Void
    private var panel: ScreenshotEditorPanel?
    private var isClosed = false
    private var isExporting = false

    init(
        document: ScreenshotDocument,
        clipboard: ClipboardMonitor,
        settings: ScreenshotSettings,
        anchorScreen: NSScreen?,
        initialTool: ScreenshotTool = .select,
        onClose: @escaping () -> Void
    ) {
        self.model = ScreenshotEditorModel(document: document, initialTool: initialTool)
        self.clipboard = clipboard
        self.settings = settings
        self.anchorScreen = anchorScreen
        self.onClose = onClose
        super.init()
    }

    func show(autoSave: Bool = false) {
        guard panel == nil else {
            panel?.makeKeyAndOrderFront(nil)
            return
        }
        showWindow(autoSave: autoSave)
    }

    // MARK: - 独立编辑窗

    // MARK: - 独立编辑窗

    private func showWindow(autoSave: Bool) {
        let document = model.document
        let logicalSize = document.logicalSize
        let screen = anchorScreen
            ?? FocusedDisplayResolver.screenAtMouse()
            ?? NSScreen.main
            ?? NSScreen.screens.first
        let visibleFrame = screen?.visibleFrame ?? CGRect(x: 0, y: 0, width: 1440, height: 900)
        let maxWindowWidth = max(320, visibleFrame.width * 0.9)
        let maxContentHeight = max(180, visibleFrame.height * 0.86 - 48)
        let maxImageWidth = max(120, maxWindowWidth - 24)
        let displayScale = min(1, maxImageWidth / max(logicalSize.width, 1))
        let imageSize = CGSize(
            width: max(1, (logicalSize.width * displayScale).rounded()),
            height: max(1, (logicalSize.height * displayScale).rounded())
        )
        let visibleImageHeight = min(imageSize.height, maxContentHeight)
        let windowWidth = min(maxWindowWidth, max(imageSize.width + 24, 820))
        let windowHeight = 47 + visibleImageHeight

        let panel = ScreenshotEditorPanel(
            contentRect: NSRect(x: 0, y: 0, width: windowWidth, height: windowHeight),
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        panel.title = "Luma"
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .ignoresCycle]
        panel.backgroundColor = .clear
        panel.isOpaque = false
        panel.hasShadow = true
        panel.isMovableByWindowBackground = true
        panel.isReleasedWhenClosed = false
        panel.delegate = self

        let rootView = ScreenshotEditorRootView(
            model: model,
            displayImageSize: imageSize,
            handle: handle,
            onCopy: { [weak self] in self?.copyAndClose() },
            onSave: { [weak self] in self?.save() },
            onDefaultAction: { [weak self] in self?.performDefaultAction() },
            onCancel: { [weak self] in self?.close() }
        )
        let hostingView = NSHostingView(rootView: rootView)
        hostingView.sizingOptions = []
        panel.contentView = hostingView
        let origin = CGPoint(
            x: visibleFrame.midX - windowWidth / 2,
            y: visibleFrame.midY - windowHeight / 2
        )
        panel.setFrame(
            NSRect(origin: origin, size: CGSize(width: windowWidth, height: windowHeight)),
            display: false
        )
        self.panel = panel
        NSApp.activate(ignoringOtherApps: true)
        panel.makeKeyAndOrderFront(nil)
        DispatchQueue.main.async { [weak self] in
            self?.handle.focusCanvas()
            if autoSave {
                self?.save()
            }
        }
    }

    func close() {
        guard !isClosed else { return }
        isClosed = true
        panel?.orderOut(nil)
        panel?.contentView = nil
        panel?.delegate = nil
        panel = nil
        onClose()
    }

    func copyAndClose() {
        guard !isExporting, !isClosed else { return }
        handle.commitTextEditing()
        let document = model.document
        isExporting = true
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let data = ScreenshotRenderer.pngData(document: document)
            DispatchQueue.main.async {
                guard let self, !self.isClosed else { return }
                self.isExporting = false
                guard let data else {
                    self.presentError(
                        title: L10n.text("复制失败", "Copy Failed"),
                        message: L10n.text("无法生成图片数据。", "Could not encode the image.")
                    )
                    return
                }
                self.clipboard.copyCapturedImage(data)
                self.close()
            }
        }
    }

    func save() {
        guard !isExporting, !isClosed, let panel else { return }
        handle.commitTextEditing()
        let savePanel = NSSavePanel()
        savePanel.allowedContentTypes = [.png]
        savePanel.canCreateDirectories = true
        savePanel.isExtensionHidden = false
        savePanel.nameFieldStringValue = Self.defaultFileName()
        savePanel.directoryURL = settings.resolvedSaveDirectoryURL()
        savePanel.beginSheetModal(for: panel) { [weak self] response in
            guard let self, response == .OK, let url = savePanel.url else { return }
            let target = url.pathExtension.lowercased() == "png"
                ? url
                : url.appendingPathExtension("png")
            self.export(to: target)
        }
    }

    func windowWillClose(_ notification: Notification) {
        guard !isClosed else { return }
        isClosed = true
        panel = nil
        onClose()
    }

    private func performDefaultAction() {
        switch settings.completionAction {
        case .copy:
            copyAndClose()
        case .save:
            save()
        }
    }

    private func export(to url: URL) {
        guard !isExporting, !isClosed else { return }
        handle.commitTextEditing()
        let document = model.document
        isExporting = true
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let data = ScreenshotRenderer.pngData(document: document)
            var writeError: Error?
            if let data {
                do {
                    try data.write(to: url, options: .atomic)
                } catch {
                    writeError = error
                }
            }
            DispatchQueue.main.async {
                guard let self, !self.isClosed else { return }
                self.isExporting = false
                if let writeError {
                    self.presentError(
                        title: L10n.text("保存失败", "Save Failed"),
                        message: writeError.localizedDescription
                    )
                    return
                }
                guard data != nil else {
                    self.presentError(
                        title: L10n.text("保存失败", "Save Failed"),
                        message: L10n.text("无法生成图片数据。", "Could not encode the image.")
                    )
                    return
                }
                self.settings.rememberSaveDirectory(url.deletingLastPathComponent())
                self.close()
            }
        }
    }

    private func presentError(title: String, message: String) {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = message
        alert.alertStyle = .warning
        alert.addButton(withTitle: L10n.text("好", "OK"))
        if let panel {
            alert.beginSheetModal(for: panel)
        } else {
            NSApp.activate(ignoringOtherApps: true)
            alert.runModal()
        }
    }

    private static func defaultFileName() -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyyMMdd-HHmmss"
        return "Luma-\(formatter.string(from: Date())).png"
    }
}

final class ScreenshotEditorPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

