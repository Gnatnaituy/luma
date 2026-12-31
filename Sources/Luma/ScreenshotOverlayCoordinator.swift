import AppKit
import CoreGraphics
import ScreenCaptureKit

enum ScreenshotOverlayMode {
    case region
    case window
}

enum ScreenshotSelectionAction {
    case edit
    case editRectangle
    case editBrush
    case copy
    case scroll
    case save
}

enum ScreenshotOverlayResult {
    case region(ScreenshotSelection, ScreenshotSelectionAction)
    case window(SCWindow)
    case cancelled
}

@MainActor
final class ScreenshotOverlayCoordinator {
    private var overlayWindows: [ScreenshotOverlayWindow] = []
    private var overlayViews: [ScreenshotOverlayView] = []
    private var completion: ((ScreenshotOverlayResult) -> Void)?
    private var didFinish = false
    private(set) var isActive = false

    init(completion: @escaping (ScreenshotOverlayResult) -> Void) {
        self.completion = completion
    }

    func start(
        mode: ScreenshotOverlayMode,
        windowCandidates: [ScreenshotWindowCandidate] = [],
        autoConfirmAction: ScreenshotSelectionAction? = nil
    ) {
        guard !isActive else { return }
        didFinish = false
        isActive = true

        let screens = NSScreen.screens
        guard !screens.isEmpty else {
            finish(.cancelled)
            return
        }

        let mouseScreen = FocusedDisplayResolver.screenAtMouse(screens: screens) ?? NSScreen.main ?? screens[0]
        NSApp.activate(ignoringOtherApps: true)

        for screen in screens {
            guard let displayID = ScreenshotGeometry.displayID(for: screen) else { continue }
            let displayBounds = ScreenshotGeometry.displayBounds(for: screen)
            let view = ScreenshotOverlayView(
                frame: NSRect(origin: .zero, size: screen.frame.size),
                mode: mode,
                displayID: displayID,
                displayBounds: displayBounds,
                windowCandidates: windowCandidates,
                autoConfirmAction: autoConfirmAction,
                onAction: { [weak self] selection, action in
                    self?.finish(.region(selection, action))
                },
                onWindow: { [weak self] window in
                    self?.finish(.window(window))
                },
                onCancel: { [weak self] in
                    self?.finish(.cancelled)
                }
            )
            let window = ScreenshotOverlayWindow(
                contentRect: screen.frame,
                styleMask: [.borderless],
                backing: .buffered,
                defer: false
            )
            window.setFrame(screen.frame, display: false)
            window.level = .screenSaver
            window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary, .ignoresCycle]
            window.backgroundColor = .clear
            window.isOpaque = false
            window.hasShadow = false
            window.ignoresMouseEvents = false
            window.acceptsMouseMovedEvents = true
            window.isReleasedWhenClosed = false
            window.sharingType = .none
            window.contentView = view
            overlayWindows.append(window)
            overlayViews.append(view)
        }

        for window in overlayWindows {
            if window.frame == mouseScreen.frame {
                window.makeKeyAndOrderFront(nil)
            } else {
                window.orderFront(nil)
            }
        }
        if let keyView = overlayViews.first(where: { $0.isOnScreen(mouseScreen) }) {
            keyView.window?.makeFirstResponder(keyView)
        }
    }

    func cancel() {
        guard isActive else { return }
        finish(.cancelled)
    }

    private func finish(_ result: ScreenshotOverlayResult) {
        guard !didFinish else { return }
        didFinish = true
        isActive = false
        let callback = completion
        for window in overlayWindows {
            window.orderOut(nil)
            window.contentView = nil
            window.close()
        }
        overlayWindows.removeAll()
        overlayViews.removeAll()
        callback?(result)
    }
}

final class ScreenshotOverlayWindow: NSWindow {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
}

final class ScreenshotOverlayView: NSView {
    private enum Handle: CaseIterable {
        case topLeft, top, topRight, right, bottomRight, bottom, bottomLeft, left
    }

    private enum Interaction {
        case none
        case creating(start: CGPoint)
        case resizing(handle: Handle, original: CGRect)
        case moving(original: CGRect, start: CGPoint, delta: CGPoint)
    }

    override var isFlipped: Bool { true }
    override var acceptsFirstResponder: Bool { true }

    private let mode: ScreenshotOverlayMode
    private let displayID: CGDirectDisplayID
    private let displayBounds: CGRect
    private let windowCandidates: [ScreenshotWindowCandidate]
    private let autoConfirmAction: ScreenshotSelectionAction?
    private let onAction: (ScreenshotSelection, ScreenshotSelectionAction) -> Void
    private let onWindow: (SCWindow) -> Void
    private let onCancel: () -> Void

    private var selectionRect: CGRect?
    private var interaction: Interaction = .none
    private var hoveredCandidateIndex: Int?
    private var toolbar: SelectionToolbarView?
    private var trackingArea: NSTrackingArea?

    init(
        frame: NSRect,
        mode: ScreenshotOverlayMode,
        displayID: CGDirectDisplayID,
        displayBounds: CGRect,
        windowCandidates: [ScreenshotWindowCandidate],
        autoConfirmAction: ScreenshotSelectionAction?,
        onAction: @escaping (ScreenshotSelection, ScreenshotSelectionAction) -> Void,
        onWindow: @escaping (SCWindow) -> Void,
        onCancel: @escaping () -> Void
    ) {
        self.mode = mode
        self.displayID = displayID
        self.displayBounds = displayBounds
        self.windowCandidates = windowCandidates
        self.autoConfirmAction = autoConfirmAction
        self.onAction = onAction
        self.onWindow = onWindow
        self.onCancel = onCancel
        super.init(frame: frame)
        wantsLayer = true
        if mode == .window {
            let toolbar = makeToolbar()
            toolbar.isHidden = true
            addSubview(toolbar)
            self.toolbar = toolbar
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func isOnScreen(_ screen: NSScreen) -> Bool {
        window?.frame == screen.frame
    }

    override func resetCursorRects() {
        discardCursorRects()
        addCursorRect(bounds, cursor: .crosshair)
    }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let trackingArea { removeTrackingArea(trackingArea) }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.activeAlways, .mouseMoved, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        trackingArea = area
    }

    private func makeToolbar() -> SelectionToolbarView {
        let toolbar = SelectionToolbarView(
            showsScroll: true,
            onRectangle: { [weak self] in self?.confirm(.editRectangle) },
            onBrush: { [weak self] in self?.confirm(.editBrush) },
            onEdit: { [weak self] in self?.confirm(.edit) },
            onCopy: { [weak self] in self?.confirm(.copy) },
            onScroll: { [weak self] in self?.confirm(.scroll) },
            onCancel: { [weak self] in self?.onCancel() }
        )
        toolbar.isHidden = true
        return toolbar
    }

    private func ensureToolbar() {
        if toolbar == nil, mode == .region {
            let view = makeToolbar()
            addSubview(view)
            toolbar = view
        }
    }

    // MARK: - Mouse

    override func mouseMoved(with event: NSEvent) {
        guard mode == .window else { return }
        let point = convert(event.locationInWindow, from: nil)
        let index = candidateIndex(at: point)
        if index != hoveredCandidateIndex {
            hoveredCandidateIndex = index
            needsDisplay = true
        }
    }

    override func mouseDown(with event: NSEvent) {
        window?.makeKey()
        window?.makeFirstResponder(self)
        let point = convert(event.locationInWindow, from: nil)

        if mode == .window {
            if let index = candidateIndex(at: point) {
                onWindow(windowCandidates[index].window)
            }
            return
        }

        if let rect = selectionRect {
            if event.clickCount == 2, rect.contains(point) {
                confirm(.edit)
                return
            }
            if let handle = handle(at: point, in: rect) {
                interaction = .resizing(handle: handle, original: rect)
                toolbar?.isHidden = true
                return
            }
            if rect.contains(point) {
                interaction = .moving(original: rect, start: point, delta: .zero)
                toolbar?.isHidden = true
                return
            }
        }

        selectionRect = CGRect(origin: point, size: .zero)
        interaction = .creating(start: point)
        toolbar?.isHidden = true
        window?.makeFirstResponder(self)
        needsDisplay = true
    }

    override func mouseDragged(with event: NSEvent) {
        guard mode == .region else { return }
        let point = clamp(convert(event.locationInWindow, from: nil))

        switch interaction {
        case .none:
            break
        case .creating(let start):
            selectionRect = CGRect(
                x: min(start.x, point.x),
                y: min(start.y, point.y),
                width: abs(point.x - start.x),
                height: abs(point.y - start.y)
            )
            needsDisplay = true
        case .resizing(let handle, let original):
            selectionRect = resizedRect(original: original, handle: handle, to: point)
            needsDisplay = true
        case .moving(let original, let start, _):
            let delta = CGPoint(x: point.x - start.x, y: point.y - start.y)
            interaction = .moving(original: original, start: start, delta: delta)
            let moved = original.offsetBy(dx: delta.x, dy: delta.y)
            let bounded = clampRect(moved)
            selectionRect = bounded
            needsDisplay = true
        }
    }

    override func mouseUp(with event: NSEvent) {
        guard mode == .region else { return }
        interaction = .none
        guard let rect = selectionRect?.standardized else {
            selectionRect = nil
            toolbar?.isHidden = true
            needsDisplay = true
            return
        }
        if rect.width < 6 || rect.height < 6 {
            selectionRect = nil
            toolbar?.isHidden = true
            needsDisplay = true
            return
        }
        let clamped = clampRect(rect)
        selectionRect = clamped
        if let autoConfirmAction {
            confirm(autoConfirmAction)
            return
        }
        ensureToolbar()
        positionToolbar(for: clamped)
        toolbar?.isHidden = false
        window?.makeFirstResponder(self)
        needsDisplay = true
    }

    // MARK: - Keyboard

    override func keyDown(with event: NSEvent) {
        if event.keyCode == 53 {
            onCancel()
            return
        }
        if mode == .window { return }

        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
        if flags.contains(.command), let chars = event.charactersIgnoringModifiers?.lowercased() {
            if chars == "c" {
                confirm(.copy)
                return
            }
            if chars == "s" {
                confirm(.save)
                return
            }
        }
        if event.keyCode == 36 || event.keyCode == 76 {
            confirm(.edit)
            return
        }
        if [123, 124, 125, 126].contains(event.keyCode), let rect = selectionRect {
            let step: CGFloat = flags.contains(.shift) ? 10 : 1
            var delta = CGPoint.zero
            switch event.keyCode {
            case 123: delta.x = -step
            case 124: delta.x = step
            case 125: delta.y = step
            case 126: delta.y = -step
            default: break
            }
            let moved = clampRect(rect.offsetBy(dx: delta.x, dy: delta.y))
            selectionRect = moved
            positionToolbar(for: moved)
            needsDisplay = true
            return
        }
        super.keyDown(with: event)
    }

    // MARK: - Drawing

    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext else { return }
        context.saveGState()
        let dim = NSColor.black.withAlphaComponent(0.32)
        let highlightRect: CGRect?

        switch mode {
        case .region:
            highlightRect = selectionRect
        case .window:
            if let index = hoveredCandidateIndex {
                highlightRect = localRect(fromQuartz: windowCandidates[index].frame)
            } else {
                highlightRect = nil
            }
        }

        if let hole = highlightRect,
           hole.width > 0, hole.height > 0 {
            let path = CGMutablePath()
            path.addRect(bounds)
            path.addRect(hole)
            context.addPath(path)
            context.setFillColor(dim.cgColor)
            context.fillPath(using: .evenOdd)
            // 高亮边框
            context.setStrokeColor(NSColor.controlAccentColor.cgColor)
            context.setLineWidth(2)
            context.stroke(hole)
        } else {
            context.setFillColor(dim.cgColor)
            context.fill(bounds)
        }

        if mode == .window, let index = hoveredCandidateIndex {
            drawWindowLabel(windowCandidates[index], highlightRect: highlightRect)
        }

        if mode == .region, let rect = selectionRect, rect.width >= 1, rect.height >= 1 {
            context.setStrokeColor(NSColor.systemRed.cgColor)
            context.setLineWidth(2)
            context.stroke(rect.insetBy(dx: 1, dy: 1))
            drawHandles(rect)
            if isIdle {
                drawSizeBadge(for: rect)
            }
        }
        context.restoreGState()
    }

    private var isIdle: Bool {
        if case .none = interaction { return true }
        return false
    }

    private func drawHandles(_ rect: CGRect) {
        let size: CGFloat = 8
        for center in handleCenters(in: rect).values {
            let handleRect = CGRect(
                x: center.x - size / 2,
                y: center.y - size / 2,
                width: size,
                height: size
            )
            NSColor.white.setFill()
            NSColor.systemRed.setStroke()
            let path = NSBezierPath(rect: handleRect)
            path.fill()
            path.lineWidth = 1.5
            path.stroke()
        }
    }

    private func drawSizeBadge(for rect: CGRect) {
        let pixelWidth = Int((rect.width * (displayID != 0 ? ScreenshotGeometry.displayScale(for: displayID) : 1)).rounded())
        let pixelHeight = Int((rect.height * (displayID != 0 ? ScreenshotGeometry.displayScale(for: displayID) : 1)).rounded())
        let text = "\(max(pixelWidth, 0)) × \(max(pixelHeight, 0)) px"
        let attributes: [NSAttributedString.Key: Any] = [
            .font: NSFont.monospacedDigitSystemFont(ofSize: 11, weight: .semibold),
            .foregroundColor: NSColor.white
        ]
        let size = (text as NSString).size(withAttributes: attributes)
        let padding: CGFloat = 6
        let badgeSize = CGSize(width: size.width + padding * 2, height: size.height + padding)
        var origin = CGPoint(x: rect.minX, y: rect.minY - badgeSize.height - 8)
        if origin.y < 8 { origin.y = rect.maxY + 8 }
        origin.x = min(max(8, origin.x), max(8, bounds.width - badgeSize.width - 8))
        let badgeRect = CGRect(origin: origin, size: badgeSize)
        NSColor.black.withAlphaComponent(0.72).setFill()
        NSBezierPath(roundedRect: badgeRect, xRadius: 5, yRadius: 5).fill()
        (text as NSString).draw(
            at: CGPoint(x: badgeRect.minX + padding, y: badgeRect.minY + padding / 2),
            withAttributes: attributes
        )
    }

    private func drawWindowLabel(_ candidate: ScreenshotWindowCandidate, highlightRect: CGRect?) {
        guard let rect = highlightRect else { return }
        let parts = [candidate.ownerName, candidate.title].filter { !$0.isEmpty }
        let text = parts.joined(separator: " — ")
        guard !text.isEmpty else { return }
        let attributes: [NSAttributedString.Key: Any] = [
            .font: NSFont.systemFont(ofSize: 12, weight: .semibold),
            .foregroundColor: NSColor.white
        ]
        let size = (text as NSString).size(withAttributes: attributes)
        let padding: CGFloat = 7
        let badgeSize = CGSize(width: min(size.width, bounds.width - 40) + padding * 2, height: size.height + padding)
        var origin = CGPoint(x: rect.minX, y: rect.minY - badgeSize.height - 8)
        if origin.y < 8 { origin.y = min(bounds.height - badgeSize.height - 8, rect.maxY + 8) }
        origin.x = min(max(8, origin.x), max(8, bounds.width - badgeSize.width - 8))
        let badgeRect = CGRect(origin: origin, size: badgeSize)
        NSColor.black.withAlphaComponent(0.75).setFill()
        NSBezierPath(roundedRect: badgeRect, xRadius: 6, yRadius: 6).fill()
        (text as NSString).draw(
            in: badgeRect.insetBy(dx: padding, dy: padding / 2),
            withAttributes: attributes
        )
    }

    // MARK: - Geometry helpers

    private func clamp(_ point: CGPoint) -> CGPoint {
        CGPoint(
            x: min(max(0, point.x), bounds.width),
            y: min(max(0, point.y), bounds.height)
        )
    }

    private func clampRect(_ rect: CGRect) -> CGRect {
        let standardized = rect.standardized
        let width = min(standardized.width, bounds.width)
        let height = min(standardized.height, bounds.height)
        let x = min(max(0, standardized.minX), bounds.width - width)
        let y = min(max(0, standardized.minY), bounds.height - height)
        return CGRect(x: x, y: y, width: width, height: height).integral
    }

    private func localRect(fromQuartz rect: CGRect) -> CGRect {
        CGRect(
            x: rect.minX - displayBounds.minX,
            y: rect.minY - displayBounds.minY,
            width: rect.width,
            height: rect.height
        )
    }

    private func candidateIndex(at localPoint: CGPoint) -> Int? {
        let globalPoint = CGPoint(
            x: displayBounds.minX + localPoint.x,
            y: displayBounds.minY + localPoint.y
        )
        return windowCandidates.firstIndex { candidate in
            candidate.frame.contains(globalPoint)
        }
    }

    private func handleCenters(in rect: CGRect) -> [Handle: CGPoint] {
        [
            .topLeft: CGPoint(x: rect.minX, y: rect.minY),
            .top: CGPoint(x: rect.midX, y: rect.minY),
            .topRight: CGPoint(x: rect.maxX, y: rect.minY),
            .right: CGPoint(x: rect.maxX, y: rect.midY),
            .bottomRight: CGPoint(x: rect.maxX, y: rect.maxY),
            .bottom: CGPoint(x: rect.midX, y: rect.maxY),
            .bottomLeft: CGPoint(x: rect.minX, y: rect.maxY),
            .left: CGPoint(x: rect.minX, y: rect.midY)
        ]
    }

    private func handle(at point: CGPoint, in rect: CGRect) -> Handle? {
        let tolerance: CGFloat = 9
        for (handle, center) in handleCenters(in: rect) {
            if abs(point.x - center.x) <= tolerance, abs(point.y - center.y) <= tolerance {
                return handle
            }
        }
        return nil
    }

    private func resizedRect(original: CGRect, handle: Handle, to point: CGPoint) -> CGRect {
        let p = clamp(point)
        var minX = original.minX
        var maxX = original.maxX
        var minY = original.minY
        var maxY = original.maxY

        switch handle {
        case .topLeft:
            minX = p.x; minY = p.y
        case .top:
            minY = p.y
        case .topRight:
            maxX = p.x; minY = p.y
        case .right:
            maxX = p.x
        case .bottomRight:
            maxX = p.x; maxY = p.y
        case .bottom:
            maxY = p.y
        case .bottomLeft:
            minX = p.x; maxY = p.y
        case .left:
            minX = p.x
        }
        if abs(maxX - minX) < 6 {
            // 保持最小尺寸，避免选区归零。
            if minX != original.minX { minX = maxX - 6 } else { maxX = minX + 6 }
        }
        if abs(maxY - minY) < 6 {
            if minY != original.minY { minY = maxY - 6 } else { maxY = minY + 6 }
        }
        return clampRect(CGRect(
            x: minX,
            y: minY,
            width: max(1, maxX - minX),
            height: max(1, maxY - minY)
        ))
    }

    private func positionToolbar(for rect: CGRect) {
        guard let toolbar else { return }
        let size = toolbar.fittingSize
        let width = min(size.width, bounds.width - 16)
        let height = size.height
        var x = rect.midX - width / 2
        var y = rect.maxY + 8
        if y + height > bounds.height - 8 {
            y = rect.minY - height - 8
        }
        if y < 8 { y = min(bounds.height - height - 8, rect.maxY + 8) }
        x = min(max(8, x), max(8, bounds.width - width - 8))
        toolbar.frame = CGRect(x: x, y: max(8, y), width: width, height: height)
    }

    private func confirm(_ action: ScreenshotSelectionAction) {
        guard let rect = selectionRect?.standardized, rect.width >= 4, rect.height >= 4 else { return }
        let selection = ScreenshotSelection(
            displayID: displayID,
            displayBounds: displayBounds,
            localRect: clampRect(rect)
        )
        onAction(selection, action)
    }
}

final class SelectionToolbarView: NSView {
    private let onRectangle: () -> Void
    private let onBrush: () -> Void
    private let onEdit: () -> Void
    private let onCopy: () -> Void
    private let onScroll: () -> Void
    private let onCancel: () -> Void
    private var buttons: [NSButton] = []

    init(
        showsScroll: Bool,
        onRectangle: @escaping () -> Void,
        onBrush: @escaping () -> Void,
        onEdit: @escaping () -> Void,
        onCopy: @escaping () -> Void,
        onScroll: @escaping () -> Void,
        onCancel: @escaping () -> Void
    ) {
        self.onRectangle = onRectangle
        self.onBrush = onBrush
        self.onEdit = onEdit
        self.onCopy = onCopy
        self.onScroll = onScroll
        self.onCancel = onCancel
        super.init(frame: .zero)
        // 选区工具栏固定用白底黑字，不跟随系统深色模式，避免覆盖层上出现黑底黑字。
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

        var specs: [(symbol: String, tooltip: String, action: Selector, gapBefore: CGFloat)] = [
            ("rectangle", L10n.text("矩形标注（进入编辑）", "Rectangle annotation (open editor)"), #selector(rectanglePressed), 0),
            ("pencil.tip", L10n.text("画笔标注（进入编辑）", "Brush annotation (open editor)"), #selector(brushPressed), 0),
            ("square.and.pencil", L10n.text("编辑", "Edit"), #selector(editPressed), 0)
        ]
        if showsScroll {
            specs.append((
                "arrow.up.and.down.square",
                L10n.text("滚动截图", "Scroll capture"),
                #selector(scrollPressed),
                0
            ))
        }
        specs.append(("xmark", L10n.text("取消", "Cancel"), #selector(cancelPressed), 0))
        // 复制是高频主操作，固定放在最右侧。
        specs.append(("doc.on.doc", L10n.text("复制", "Copy"), #selector(copyPressed), 4))

        var x: CGFloat = 4
        let height: CGFloat = 38
        let spacing: CGFloat = 4
        let symbolConfiguration = NSImage.SymbolConfiguration(pointSize: 12, weight: .semibold)

        for spec in specs {
            x += spec.gapBefore
            let image = NSImage(systemSymbolName: spec.symbol, accessibilityDescription: spec.tooltip)?
                .withSymbolConfiguration(symbolConfiguration) ?? NSImage()
            let button = NSButton(image: image, target: self, action: spec.action)
            button.bezelStyle = .rounded
            button.controlSize = .regular
            button.imagePosition = .imageOnly
            button.contentTintColor = .black
            button.toolTip = spec.tooltip
            button.setAccessibilityLabel(spec.tooltip)
            button.sizeToFit()
            let buttonHeight: CGFloat = 30
            let buttonWidth = max(30, button.frame.width + 4)
            button.frame = CGRect(
                x: x,
                y: (height - buttonHeight) / 2,
                width: buttonWidth,
                height: buttonHeight
            )
            addSubview(button)
            buttons.append(button)
            x += buttonWidth + spacing
        }
        let width = x
        frame = CGRect(x: 0, y: 0, width: width, height: height)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var fittingSize: NSSize {
        NSSize(width: frame.width, height: frame.height)
    }

    override var acceptsFirstResponder: Bool { false }

    @objc private func rectanglePressed() { onRectangle() }
    @objc private func brushPressed() { onBrush() }
    @objc private func editPressed() { onEdit() }
    @objc private func copyPressed() { onCopy() }
    @objc private func scrollPressed() { onScroll() }
    @objc private func cancelPressed() { onCancel() }
}
