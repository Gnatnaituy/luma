import AppKit
import Combine
import Foundation

@MainActor
final class ScreenshotController: ObservableObject {
    @Published private(set) var hasScreenRecordingPermission: Bool

    private let clipboard: ClipboardMonitor
    private let settings: ScreenshotSettings
    private let captureService = ScreenshotCaptureService()
    private let hideLauncher: () -> Void

    private var overlayCoordinator: ScreenshotOverlayCoordinator?
    private var editorController: ScreenshotEditorController?
    private var scrollController: ScrollCaptureController?
    private var didRequestPermissionThisSession = false
    private var isCapturing = false
    private var activeSession = 0

    init(
        clipboard: ClipboardMonitor,
        settings: ScreenshotSettings,
        hideLauncher: @escaping () -> Void
    ) {
        self.clipboard = clipboard
        self.settings = settings
        self.hideLauncher = hideLauncher
        self.hasScreenRecordingPermission = ScreenshotCaptureService.hasScreenRecordingPermission()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(applicationDidBecomeActive),
            name: NSApplication.didBecomeActiveNotification,
            object: nil
        )
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func applicationDidBecomeActive() {
        refreshPermission()
    }

    func refreshPermission() {
        let granted = ScreenshotCaptureService.hasScreenRecordingPermission()
        if hasScreenRecordingPermission != granted {
            hasScreenRecordingPermission = granted
        }
    }

    // MARK: - Entry points

    func startRegionCapture() {
        beginSelection(mode: .region)
    }

    func startWindowCapture() {
        beginSelection(mode: .window)
    }

    func startScrollCaptureFlow() {
        beginSelection(mode: .region, scrollAfterSelection: true)
    }

    func startFullScreenCapture() {
        guard ensurePermission() else { return }
        guard editorController == nil else { return }
        cancelActiveCapture()
        guard let screen = FocusedDisplayResolver.screenAtMouse() ?? NSScreen.main ?? NSScreen.screens.first,
              let displayID = ScreenshotGeometry.displayID(for: screen) else {
            return
        }
        hideLauncher()
        isCapturing = true
        let session = activeSession
        Task { [weak self] in
            guard let self else { return }
            do {
                let captured = try await self.captureService.captureDisplay(displayID: displayID)
                guard self.activeSession == session else { return }
                self.handleCaptured(captured, action: .edit, anchorScreen: screen)
            } catch {
                guard self.activeSession == session else { return }
                self.handleCaptureError(error)
            }
        }
    }

    func openScreenRecordingSettings() {
        refreshPermission()
        guard let url = URL(
            string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"
        ) else { return }
        NSWorkspace.shared.open(url)
    }

    func cancelActiveCapture() {
        activeSession += 1
        overlayCoordinator?.cancel()
        overlayCoordinator = nil
        scrollController?.cancel()
        scrollController = nil
    }

    func shutdown() {
        cancelActiveCapture()
        editorController?.close()
        editorController = nil
        isCapturing = false
    }

    // MARK: - Selection

    private func beginSelection(mode: ScreenshotOverlayMode, scrollAfterSelection: Bool = false) {
        guard ensurePermission() else { return }
        guard editorController == nil else { return }
        cancelActiveCapture()
        hideLauncher()
        isCapturing = true
        let session = activeSession

        let coordinator = ScreenshotOverlayCoordinator { [weak self] result in
            self?.handleOverlayResult(result, session: session)
        }
        overlayCoordinator = coordinator

        if mode == .window {
            Task { [weak self, weak coordinator] in
                guard let self, let coordinator else { return }
                let candidates = (try? await self.captureService.windowCandidates()) ?? []
                guard self.overlayCoordinator === coordinator, !coordinator.isActive else { return }
                coordinator.start(mode: .window, windowCandidates: candidates)
            }
        } else {
            coordinator.start(
                mode: .region,
                windowCandidates: [],
                autoConfirmAction: scrollAfterSelection ? .scroll : nil
            )
        }
    }

    private func handleOverlayResult(_ result: ScreenshotOverlayResult, session: Int) {
        guard session == activeSession else { return }
        overlayCoordinator = nil
        switch result {
        case .cancelled:
            isCapturing = false
        case .region(let selection, let action):
            let anchorScreen = ScreenshotGeometry.screen(for: selection.displayID)
            if action == .scroll {
                startScrollCapture(selection: selection, anchorScreen: anchorScreen, session: session)
                return
            }
            Task { [weak self] in
                guard let self else { return }
                do {
                    let captured = try await self.captureService.captureRegion(
                        displayID: selection.displayID,
                        localRectPoints: selection.localRect
                    )
                    guard self.activeSession == session else { return }
                    self.handleCaptured(
                        captured,
                        action: action,
                        anchorScreen: anchorScreen
                    )
                } catch {
                    guard self.activeSession == session else { return }
                    self.handleCaptureError(error)
                }
            }
        case .window(let window):
            Task { [weak self] in
                guard let self else { return }
                do {
                    let captured = try await self.captureService.captureWindow(window)
                    guard self.activeSession == session else { return }
                    let screen = ScreenshotGeometry.screen(containingQuartzRect: window.frame)
                    self.handleCaptured(captured, action: .edit, anchorScreen: screen)
                } catch {
                    guard self.activeSession == session else { return }
                    self.handleCaptureError(error)
                }
            }
        }
    }

    private func handleCaptured(
        _ captured: CapturedScreenshot,
        action: ScreenshotSelectionAction,
        anchorScreen: NSScreen?
    ) {
        let document = ScreenshotDocument(image: captured.image, scale: captured.pixelScale)
        switch action {
        case .edit, .scroll:
            openEditor(document: document, anchorScreen: anchorScreen, autoSave: false)
        case .editRectangle:
            openEditor(
                document: document,
                anchorScreen: anchorScreen,
                autoSave: false,
                initialTool: .rectangle
            )
        case .editBrush:
            openEditor(
                document: document,
                anchorScreen: anchorScreen,
                autoSave: false,
                initialTool: .brush
            )
        case .save:
            openEditor(document: document, anchorScreen: anchorScreen, autoSave: true)
        case .copy:
            copyDirect(document: document)
        }
    }

    private func openEditor(
        document: ScreenshotDocument,
        anchorScreen: NSScreen?,
        autoSave: Bool,
        initialTool: ScreenshotTool = .select
    ) {
        guard editorController == nil else {
            isCapturing = false
            return
        }
        let controller = ScreenshotEditorController(
            document: document,
            clipboard: clipboard,
            settings: settings,
            anchorScreen: anchorScreen,
            initialTool: initialTool,
            onClose: { [weak self] in
                self?.editorController = nil
                self?.isCapturing = false
            }
        )
        editorController = controller
        controller.show(autoSave: autoSave)
    }

    private func copyDirect(document: ScreenshotDocument) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let data = ScreenshotRenderer.pngData(document: document)
            DispatchQueue.main.async {
                guard let self else { return }
                guard let data else {
                    self.isCapturing = false
                    self.presentError(L10n.text("复制失败", "Copy Failed"), L10n.text(
                        "无法生成图片数据。",
                        "Could not encode the image."
                    ))
                    return
                }
                self.clipboard.copyCapturedImage(data)
                self.isCapturing = false
            }
        }
    }

    // MARK: - Scroll capture

    private func startScrollCapture(
        selection: ScreenshotSelection,
        anchorScreen: NSScreen?,
        session: Int
    ) {
        isCapturing = true
        let controller = ScrollCaptureController(
            selection: selection,
            service: captureService,
            onComplete: { [weak self] captured in
                guard let self, self.activeSession == session else { return }
                self.scrollController = nil
                let document = ScreenshotDocument(image: captured.image, scale: captured.pixelScale)
                self.openEditor(
                    document: document,
                    anchorScreen: anchorScreen,
                    autoSave: false
                )
            },
            onCancel: { [weak self] in
                guard let self else { return }
                self.scrollController = nil
                if self.activeSession == session {
                    self.isCapturing = false
                }
            }
        )
        scrollController = controller
        controller.start()
    }

    // MARK: - Permission & errors

    private func ensurePermission() -> Bool {
        refreshPermission()
        if hasScreenRecordingPermission { return true }
        if !didRequestPermissionThisSession {
            didRequestPermissionThisSession = true
            NSApp.activate(ignoringOtherApps: true)
            _ = ScreenshotCaptureService.requestScreenRecordingPermission()
            refreshPermission()
            if hasScreenRecordingPermission { return true }
        }
        presentPermissionAlert()
        return false
    }

    private func presentPermissionAlert() {
        let alert = NSAlert()
        alert.messageText = L10n.text("需要屏幕录制权限", "Screen Recording Permission Required")
        alert.informativeText = L10n.text(
            "Luma 需要「屏幕录制」权限才能截图。截图只在本机处理，不会上传。请在“系统设置 → 隐私与安全性 → 屏幕录制”中允许 Luma，然后重新尝试。",
            "Luma needs Screen Recording permission to take screenshots. Screenshots are processed on device and never uploaded. Allow Luma in System Settings → Privacy & Security → Screen Recording, then try again."
        )
        alert.alertStyle = .informational
        alert.addButton(withTitle: L10n.text("打开系统设置", "Open System Settings"))
        alert.addButton(withTitle: L10n.text("稍后", "Later"))
        NSApp.activate(ignoringOtherApps: true)
        let response = alert.runModal()
        if response == .alertFirstButtonReturn {
            openScreenRecordingSettings()
        }
    }

    private func handleCaptureError(_ error: Error) {
        isCapturing = false
        refreshPermission()
        if case ScreenshotCaptureError.permissionDenied = error {
            presentPermissionAlert()
            return
        }
        presentError(L10n.text("截图失败", "Capture Failed"), error.localizedDescription)
    }

    private func presentError(_ title: String, _ message: String) {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = message
        alert.alertStyle = .warning
        alert.addButton(withTitle: L10n.text("好", "OK"))
        NSApp.activate(ignoringOtherApps: true)
        alert.runModal()
    }
}
