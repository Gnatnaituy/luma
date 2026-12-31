import AppKit
import CoreGraphics

@MainActor
final class ScrollCaptureController {
    private let selection: ScreenshotSelection
    private let service: ScreenshotCaptureService
    private let onComplete: (CapturedScreenshot) -> Void
    private let onCancel: () -> Void

    private var borderWindow: NSWindow?
    private var borderView: ScrollCaptureBorderView?
    private var controlPanel: ScrollControlPanel?
    private var controlView: ScrollControlBarView?
    private var captureTask: Task<Void, Never>?
    private var stitcher: ScrollStitcherActor?
    private var pixelScale: CGFloat = 1
    private var generation = 0
    private var isPaused = false
    private var isFinishing = false
    private var didFinish = false
    private var currentHeight = 0
    private var acceptedFrames = 0
    private var limitReached = false

    init(
        selection: ScreenshotSelection,
        service: ScreenshotCaptureService,
        onComplete: @escaping (CapturedScreenshot) -> Void,
        onCancel: @escaping () -> Void
    ) {
        self.selection = selection
        self.service = service
        self.onComplete = onComplete
        self.onCancel = onCancel
        self.pixelScale = ScreenshotGeometry.displayScale(for: selection.displayID)
    }

    func start() {
        guard borderWindow == nil else { return }
        showOverlays()
        restart()
    }

    func cancel() {
        guard !didFinish else { return }
        didFinish = true
        generation += 1
        captureTask?.cancel()
        captureTask = nil
        closeOverlayWindows()
        onCancel()
    }

    private func showOverlays() {
        guard let screen = ScreenshotGeometry.screen(for: selection.displayID) else {
            cancel()
            return
        }
        NSApp.activate(ignoringOtherApps: true)

        let border = NSWindow(
            contentRect: screen.frame,
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        border.setFrame(screen.frame, display: false)
        border.level = .screenSaver
        border.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary, .ignoresCycle]
        border.backgroundColor = .clear
        border.isOpaque = false
        border.hasShadow = false
        border.ignoresMouseEvents = true
        border.isReleasedWhenClosed = false
        border.sharingType = .none
        let borderView = ScrollCaptureBorderView(
            frame: NSRect(origin: .zero, size: screen.frame.size),
            selectionLocalRect: selection.localRect
        )
        border.contentView = borderView
        border.orderFront(nil)
        self.borderWindow = border
        self.borderView = borderView

        let control = ScrollControlBarView(
            onContinue: { [weak self] in self?.resume() },
            onDone: { [weak self] in self?.finish() },
            onRestart: { [weak self] in self?.restart() },
            onCancel: { [weak self] in self?.cancel() }
        )
        control.setStatus(L10n.text(
            "在框选区域内上下滚动，Luma 会自动拼接；完成后点击「完成」。",
            "Scroll up or down inside the selected area. Luma stitches automatically; click Done when finished."
        ))
        control.setPaused(false)

        let barSize = control.preferredSize
        let localRect = selection.localRect
        let displaySize = selection.displayBounds.size
        var barX = localRect.midX - barSize.width / 2
        barX = min(max(8, barX), max(8, displaySize.width - barSize.width - 8))
        var localTop = localRect.maxY + 10
        if localTop + barSize.height > displaySize.height - 8 {
            localTop = localRect.minY - barSize.height - 10
        }
        localTop = min(max(8, localTop), max(8, displaySize.height - barSize.height - 8))
        let appKitX = screen.frame.minX + barX
        let appKitY = screen.frame.maxY - localTop - barSize.height

        let panel = ScrollControlPanel(
            contentRect: NSRect(x: appKitX, y: appKitY, width: barSize.width, height: barSize.height),
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )
        panel.setFrame(
            NSRect(x: appKitX, y: appKitY, width: barSize.width, height: barSize.height),
            display: false
        )
        panel.level = NSWindow.Level(rawValue: NSWindow.Level.screenSaver.rawValue + 1)
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary, .ignoresCycle]
        panel.backgroundColor = .clear
        panel.isOpaque = false
        panel.hasShadow = true
        panel.hidesOnDeactivate = false
        panel.isFloatingPanel = true
        panel.becomesKeyOnlyIfNeeded = true
        panel.isReleasedWhenClosed = false
        panel.sharingType = .none
        panel.contentView = control
        panel.orderFront(nil)
        self.controlPanel = panel
        self.controlView = control
    }

    private func restart() {
        guard !didFinish else { return }
        generation += 1
        captureTask?.cancel()
        captureTask = nil
        stitcher = ScrollStitcherActor()
        currentHeight = 0
        acceptedFrames = 0
        isPaused = false
        isFinishing = false
        limitReached = false
        controlView?.setPaused(false)
        controlView?.setStatus(L10n.text(
            "在框选区域内上下滚动，Luma 会自动拼接；完成后点击「完成」。",
            "Scroll up or down inside the selected area. Luma stitches automatically; click Done when finished."
        ))
        startLoop(generation: generation)
    }

    private func startLoop(generation currentGeneration: Int) {
        captureTask?.cancel()
        captureTask = Task { [weak self] in
            guard let self else { return }
            await self.runLoop(generation: currentGeneration)
        }
    }

    private func runLoop(generation loopGeneration: Int) async {
        while !Task.isCancelled, !didFinish, generation == loopGeneration, !isFinishing {
            if isPaused || limitReached { return }
            do {
                let captured = try await service.captureRegionFast(
                    displayID: selection.displayID,
                    localRectPoints: selection.localRect
                )
                guard !Task.isCancelled, generation == loopGeneration, !didFinish, !isFinishing else { return }
                pixelScale = captured.pixelScale
                guard let stitcher else { return }
                let result = await stitcher.ingest(image: captured.image)
                guard !Task.isCancelled, generation == loopGeneration, !didFinish, !isFinishing else { return }
                switch result.outcome {
                case .unchanged:
                    break
                case .appended(let height):
                    currentHeight = height
                    acceptedFrames += 1
                    updateProgressStatus()
                case .moved(let height):
                    currentHeight = height
                    updateProgressStatus()
                case .paused(let reason):
                    pause(reason: reason)
                    return
                case .limitReached:
                    limitReached = true
                    currentHeight = result.height
                    controlView?.setPaused(false)
                    controlView?.setStatus(L10n.text(
                        "已达到长图高度上限，点击「完成」保留当前结果。",
                        "Maximum long-image height reached. Click Done to keep the current result."
                    ))
                    return
                }
            } catch {
                // 捕获失败（权限被撤销、显示器变化等）时暂停，让用户选择继续、重来或取消。
                pause(error: error)
                return
            }
            if Task.isCancelled || generation != loopGeneration { return }
            try? await Task.sleep(nanoseconds: 240_000_000)
        }
    }

    private func pause(reason: ScrollStitchPauseReason) {
        isPaused = true
        let message: String
        switch reason {
        case .invalidFrame:
            message = L10n.text(
                "无法读取画面，已暂停。可点击「继续」或「重新开始」。",
                "Could not read the frame and paused. Continue or restart."
            )
        case .insufficientOverlap:
            message = L10n.text(
                "滚动幅度过大或重叠不足，已暂停。请往回滚动一点后点击「继续」，或重新开始。",
                "Scroll jump too large or overlap too small. Scroll back a little and click Continue, or restart."
            )
        case .unexpectedChange:
            message = L10n.text(
                "画面变化较大，已暂停。请确认内容后点击「继续」或「重新开始」。",
                "The content changed significantly and paused. Check it, then continue or restart."
            )
        }
        controlView?.setPaused(true)
        controlView?.setStatus(message)
    }

    private func pause(error: Error) {
        isPaused = true
        controlView?.setPaused(true)
        controlView?.setStatus(L10n.text(
            "截屏失败：\(error.localizedDescription)。可点击「继续」重试或取消。",
            "Capture failed: \(error.localizedDescription). Click Continue to retry or cancel."
        ))
    }

    private func resume() {
        guard isPaused, !limitReached, !didFinish else { return }
        isPaused = false
        controlView?.setPaused(false)
        updateProgressStatus()
        startLoop(generation: generation)
    }

    private func updateProgressStatus() {
        guard !isPaused, !limitReached else { return }
        if acceptedFrames <= 1 {
            controlView?.setStatus(L10n.text(
                "在框选区域内上下滚动，Luma 会自动拼接；完成后点击「完成」。",
                "Scroll up or down inside the selected area. Luma stitches automatically; click Done when finished."
            ))
        } else {
            controlView?.setStatus(L10n.text(
                "已拼接 \(currentHeight) px（\(acceptedFrames) 帧）；继续滚动，完成后点击「完成」。",
                "Stitched \(currentHeight) px (\(acceptedFrames) frames). Keep scrolling, then click Done."
            ))
        }
    }

    private func finish() {
        guard !isFinishing, !didFinish else { return }
        isFinishing = true
        captureTask?.cancel()
        captureTask = nil
        controlView?.setStatus(L10n.text("正在生成长图…", "Generating long image…"))
        let actor = stitcher
        Task { [weak self] in
            let image = await actor?.makeImage()
            await MainActor.run {
                guard let self, !self.didFinish else { return }
                self.didFinish = true
                self.closeOverlayWindows()
                if let image, image.width > 0, image.height > 0 {
                    self.onComplete(CapturedScreenshot(image: image, pixelScale: self.pixelScale))
                } else {
                    self.onCancel()
                }
            }
        }
    }

    private func closeOverlayWindows() {
        borderWindow?.orderOut(nil)
        borderWindow?.contentView = nil
        borderWindow?.close()
        borderWindow = nil
        borderView = nil
        controlPanel?.orderOut(nil)
        controlPanel?.contentView = nil
        controlPanel?.close()
        controlPanel = nil
        controlView = nil
    }
}

actor ScrollStitcherActor {
    private var stitcher = ScrollStitcher()

    func ingest(image: CGImage) -> (outcome: ScrollStitchOutcome, height: Int) {
        guard let frame = ScrollFrameConverter.makeFrame(from: image) else {
            return (.paused(.invalidFrame), stitcher.stitchedHeight)
        }
        let outcome = stitcher.ingest(frame)
        return (outcome, stitcher.stitchedHeight)
    }

    func makeImage() -> CGImage? {
        stitcher.makeImage()
    }

    func reset() {
        stitcher.reset()
    }
}

final class ScrollControlPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
}

final class ScrollCaptureBorderView: NSView {
    override var isFlipped: Bool { true }
    private let selectionLocalRect: CGRect

    init(frame frameRect: NSRect, selectionLocalRect: CGRect) {
        self.selectionLocalRect = selectionLocalRect
        super.init(frame: frameRect)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext else { return }
        let path = CGMutablePath()
        path.addRect(bounds)
        path.addRect(selectionLocalRect)
        context.addPath(path)
        context.setFillColor(NSColor.black.withAlphaComponent(0.16).cgColor)
        context.fillPath(using: .evenOdd)
        context.setStrokeColor(NSColor.controlAccentColor.cgColor)
        context.setLineWidth(2)
        context.stroke(selectionLocalRect)
    }
}

final class ScrollControlBarView: NSView {
    private let onContinue: () -> Void
    private let onDone: () -> Void
    private let onRestart: () -> Void
    private let onCancel: () -> Void

    private let statusLabel = NSTextField(labelWithString: "")
    private var continueButton: NSButton?
    private var doneButton: NSButton?
    private var restartButton: NSButton?
    private var cancelButton: NSButton?
    private(set) var preferredSize = NSSize(width: 420, height: 44)
    private var isPaused = false

    init(
        onContinue: @escaping () -> Void,
        onDone: @escaping () -> Void,
        onRestart: @escaping () -> Void,
        onCancel: @escaping () -> Void
    ) {
        self.onContinue = onContinue
        self.onDone = onDone
        self.onRestart = onRestart
        self.onCancel = onCancel
        super.init(frame: .zero)
        // 滚动截图控制栏固定白底黑字，不跟随系统深色模式。
        appearance = NSAppearance(named: .aqua)
        wantsLayer = true
        layer?.backgroundColor = NSColor.white.withAlphaComponent(0.97).cgColor
        layer?.cornerRadius = 10
        layer?.borderWidth = 1
        layer?.borderColor = NSColor.black.withAlphaComponent(0.16).cgColor
        layer?.shadowColor = NSColor.black.cgColor
        layer?.shadowOpacity = 0.22
        layer?.shadowRadius = 6
        layer?.shadowOffset = CGSize(width: 0, height: 2)

        statusLabel.textColor = .black
        statusLabel.font = NSFont.systemFont(ofSize: 12, weight: .medium)
        statusLabel.maximumNumberOfLines = 2
        statusLabel.lineBreakMode = .byWordWrapping
        statusLabel.isEditable = false
        statusLabel.isSelectable = false
        statusLabel.drawsBackground = false
        statusLabel.isBezeled = false
        addSubview(statusLabel)

        let specs: [(() -> Void, String, Selector)] = [
            (onContinue, L10n.text("继续", "Continue"), #selector(continuePressed)),
            (onDone, L10n.text("完成", "Done"), #selector(donePressed)),
            (onRestart, L10n.text("重新开始", "Restart"), #selector(restartPressed)),
            (onCancel, L10n.text("取消", "Cancel"), #selector(cancelPressed))
        ]
        var buttons: [NSButton] = []
        for (_, title, selector) in specs {
            let button = NSButton(title: title, target: self, action: selector)
            button.bezelStyle = .rounded
            button.controlSize = .small
            button.font = NSFont.systemFont(ofSize: 12, weight: .semibold)
            button.attributedTitle = NSAttributedString(
                string: title,
                attributes: [
                    .font: NSFont.systemFont(ofSize: 12, weight: .semibold),
                    .foregroundColor: NSColor.black
                ]
            )
            button.contentTintColor = .black
            button.sizeToFit()
            addSubview(button)
            buttons.append(button)
        }
        continueButton = buttons[0]
        doneButton = buttons[1]
        restartButton = buttons[2]
        cancelButton = buttons[3]
        layoutContents()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setStatus(_ text: String) {
        statusLabel.stringValue = text
    }

    func setPaused(_ paused: Bool) {
        isPaused = paused
        continueButton?.isEnabled = paused
    }

    private func layoutContents() {
        let padding: CGFloat = 10
        let buttonHeight: CGFloat = 24
        let buttons = [continueButton, doneButton, restartButton, cancelButton].compactMap { $0 }
        var totalButtonsWidth: CGFloat = 0
        for button in buttons {
            totalButtonsWidth += button.frame.width + 6
        }
        totalButtonsWidth = max(0, totalButtonsWidth - 6)
        let labelWidth: CGFloat = 250
        let width = padding + labelWidth + 10 + totalButtonsWidth + padding
        let height: CGFloat = 44
        preferredSize = NSSize(width: width, height: height)
        statusLabel.frame = CGRect(
            x: padding,
            y: (height - 32) / 2,
            width: labelWidth,
            height: 32
        )
        var x = padding + labelWidth + 10
        for button in buttons {
            let buttonWidth = button.frame.width
            button.frame = CGRect(
                x: x,
                y: (height - buttonHeight) / 2,
                width: buttonWidth,
                height: buttonHeight
            )
            x += buttonWidth + 6
        }
    }

    @objc private func continuePressed() {
        guard isPaused else { return }
        onContinue()
    }

    @objc private func donePressed() { onDone() }
    @objc private func restartPressed() { onRestart() }
    @objc private func cancelPressed() { onCancel() }
}
