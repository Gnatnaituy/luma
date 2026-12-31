import AppKit
import SwiftUI

final class AnnotationCanvasHandle {
    weak var canvasView: AnnotationCanvasView?

    func commitTextEditing() {
        canvasView?.commitTextEditing()
    }

    func focusCanvas() {
        canvasView?.focusCanvas()
    }
}

struct AnnotationCanvasViewRepresentable: NSViewRepresentable {
    @ObservedObject var model: ScreenshotEditorModel
    let handle: AnnotationCanvasHandle
    let onCopy: () -> Void
    let onSave: () -> Void
    let onDefaultAction: () -> Void
    let onCancel: () -> Void

    func makeNSView(context: Context) -> AnnotationCanvasView {
        let view = AnnotationCanvasView()
        view.model = model
        view.handle = handle
        view.onCopy = onCopy
        view.onSave = onSave
        view.onDefaultAction = onDefaultAction
        view.onCancel = onCancel
        handle.canvasView = view
        return view
    }

    func updateNSView(_ view: AnnotationCanvasView, context: Context) {
        view.model = model
        view.handle = handle
        view.onCopy = onCopy
        view.onSave = onSave
        view.onDefaultAction = onDefaultAction
        view.onCancel = onCancel
        handle.canvasView = view
        view.syncWithModel()
    }
}

final class AnnotationCanvasView: NSView {
    var model: ScreenshotEditorModel?
    var handle: AnnotationCanvasHandle?
    var onCopy: (() -> Void)?
    var onSave: (() -> Void)?
    var onDefaultAction: (() -> Void)?
    var onCancel: (() -> Void)?

    private var textEditor: ScreenshotTextView?
    private var textOriginPixel: CGPoint?
    private var lastTool: ScreenshotTool = .select

    override var isFlipped: Bool { false }
    override var acceptsFirstResponder: Bool { true }

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        wantsLayer = true
        layer?.backgroundColor = NSColor.black.cgColor
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func syncWithModel() {
        guard let model else { return }
        if model.selectedTool != lastTool {
            if textEditor != nil {
                commitTextEditing()
            }
            lastTool = model.selectedTool
            window?.invalidateCursorRects(for: self)
        }
        needsDisplay = true
    }

    func focusCanvas() {
        guard textEditor == nil else { return }
        window?.makeFirstResponder(self)
    }

    override func resetCursorRects() {
        discardCursorRects()
        let tool = model?.selectedTool ?? .select
        addCursorRect(bounds, cursor: tool == .select ? .arrow : .crosshair)
    }

    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext,
              let model else { return }
        context.saveGState()
        ScreenshotRenderer.draw(document: model.document, in: context, targetRect: bounds)

        if let id = model.selectedAnnotationID,
           let annotation = model.annotation(for: id) {
            let box = ScreenshotRenderer.boundingBox(for: annotation, scale: model.scale)
            if !box.isNull {
                let viewRect = rectInView(fromPixelRect: box, model: model).insetBy(dx: -2, dy: -2)
                context.setStrokeColor(NSColor.controlAccentColor.cgColor)
                context.setLineWidth(1.5)
                context.setLineDash(phase: 0, lengths: [5, 4])
                context.stroke(viewRect)
                context.setLineDash(phase: 0, lengths: [])
            }
        }
        context.restoreGState()
    }

    // MARK: - Coordinates

    private func pixelPoint(from event: NSEvent) -> CGPoint {
        guard let model else { return .zero }
        let point = convert(event.locationInWindow, from: nil)
        let pixelSize = model.document.pixelSize
        let topY = bounds.height - point.y
        return CGPoint(
            x: min(max(0, point.x), bounds.width) / max(bounds.width, 1) * pixelSize.width,
            y: min(max(0, topY), bounds.height) / max(bounds.height, 1) * pixelSize.height
        )
    }

    private func rectInView(fromPixelRect rect: CGRect, model: ScreenshotEditorModel) -> CGRect {
        let pixelSize = model.document.pixelSize
        let sx = bounds.width / max(pixelSize.width, 1)
        let sy = bounds.height / max(pixelSize.height, 1)
        return CGRect(
            x: rect.minX * sx,
            y: bounds.height - rect.maxY * sy,
            width: rect.width * sx,
            height: rect.height * sy
        )
    }

    private var viewPointsPerPixel: CGFloat {
        guard let model else { return 1 }
        return bounds.width / max(model.document.pixelSize.width, 1)
    }

    // MARK: - Mouse

    override func mouseDown(with event: NSEvent) {
        guard let model else { return }
        window?.makeFirstResponder(self)
        if textEditor != nil {
            commitTextEditing()
            return
        }
        let point = pixelPoint(from: event)
        switch model.selectedTool {
        case .select:
            let tolerance = 8 / max(viewPointsPerPixel, 0.0001)
            model.select(at: point, tolerance: tolerance)
        case .text:
            beginTextEditing(at: point, model: model)
        default:
            model.beginAnnotation(at: point)
        }
        needsDisplay = true
    }

    override func mouseDragged(with event: NSEvent) {
        guard textEditor == nil, let model else { return }
        model.updateInteraction(at: pixelPoint(from: event))
        needsDisplay = true
    }

    override func mouseUp(with event: NSEvent) {
        guard textEditor == nil, let model else { return }
        model.endInteraction()
        needsDisplay = true
    }

    // MARK: - Keyboard

    override func keyDown(with event: NSEvent) {
        guard let model else {
            super.keyDown(with: event)
            return
        }
        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
        let keyCode = event.keyCode

        if keyCode == 53 {
            onCancel?()
            return
        }
        if keyCode == 51 || keyCode == 117 {
            model.deleteSelected()
            needsDisplay = true
            return
        }
        if keyCode == 36 || keyCode == 76 {
            onDefaultAction?()
            return
        }
        if flags.contains(.command), let chars = event.charactersIgnoringModifiers?.lowercased() {
            switch chars {
            case "c":
                onCopy?()
                return
            case "s":
                onSave?()
                return
            case "z":
                if flags.contains(.shift) { model.redo() } else { model.undo() }
                needsDisplay = true
                return
            default:
                break
            }
        }
        if flags.intersection([.command, .option, .control]).isEmpty,
           let chars = event.charactersIgnoringModifiers?.lowercased(),
           model.selectToolShortcut(chars) {
            needsDisplay = true
            return
        }
        super.keyDown(with: event)
    }

    // MARK: - Text editing

    private func beginTextEditing(at pixelPoint: CGPoint, model: ScreenshotEditorModel) {
        let logicalScale = bounds.width / max(model.document.logicalSize.width, 1)
        let fontSize = max(11, 15 * logicalScale)
        let font = NSFont.systemFont(ofSize: fontSize)
        let lineHeight = ceil(font.ascender - font.descender + font.leading) + 6
        let pixelSize = model.document.pixelSize
        let x = min(max(0, pixelPoint.x / max(pixelSize.width, 1) * bounds.width), max(0, bounds.width - 80))
        let topY = min(max(0, pixelPoint.y / max(pixelSize.height, 1) * bounds.height), max(0, bounds.height - lineHeight))
        let width = min(max(180, bounds.width - x - 8), 360)
        let frame = CGRect(x: x, y: bounds.height - topY - lineHeight, width: width, height: lineHeight)

        let editor = ScreenshotTextView(frame: frame)
        editor.font = font
        editor.textColor = model.selectedColor.nsColor
        editor.insertionPointColor = model.selectedColor.nsColor
        editor.drawsBackground = false
        editor.isRichText = false
        editor.isAutomaticQuoteSubstitutionEnabled = false
        editor.isAutomaticDashSubstitutionEnabled = false
        editor.isAutomaticTextReplacementEnabled = false
        editor.isAutomaticSpellingCorrectionEnabled = false
        editor.allowsUndo = true
        editor.isVerticallyResizable = false
        editor.isHorizontallyResizable = false
        editor.textContainerInset = .zero
        editor.textContainer?.lineFragmentPadding = 2
        editor.onCommit = { [weak self] in self?.commitTextEditing() }
        addSubview(editor)
        textEditor = editor
        textOriginPixel = pixelPoint
        window?.makeFirstResponder(editor)
        needsDisplay = true
    }

    func commitTextEditing() {
        guard let editor = textEditor else { return }
        if editor.hasMarkedText() {
            editor.unmarkText()
        }
        let string = editor.string
        let origin = textOriginPixel
        textEditor = nil
        textOriginPixel = nil
        if window?.firstResponder === editor {
            window?.makeFirstResponder(self)
        }
        editor.removeFromSuperview()
        if let origin, let model, !string.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            model.addText(origin: origin, string: string)
        }
        needsDisplay = true
    }
}

final class ScreenshotTextView: NSTextView {
    var onCommit: (() -> Void)?

    override func keyDown(with event: NSEvent) {
        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
        if event.keyCode == 53 {
            onCommit?()
            return
        }
        if (event.keyCode == 36 || event.keyCode == 76), flags.contains(.command) {
            onCommit?()
            return
        }
        super.keyDown(with: event)
    }
}
