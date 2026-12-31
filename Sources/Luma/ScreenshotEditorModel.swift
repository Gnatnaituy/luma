import CoreGraphics
import Foundation

@MainActor
final class ScreenshotEditorModel: ObservableObject {
    @Published private(set) var document: ScreenshotDocument
    @Published var selectedTool: ScreenshotTool = .select
    @Published private(set) var selectedColor: ScreenshotColor = .red
    @Published private(set) var selectedLineWidth: CGFloat = ScreenshotLineWidth.medium.rawValue
    @Published private(set) var selectedAnnotationID: UUID?
    @Published private(set) var canUndo = false
    @Published private(set) var canRedo = false

    private var history = ScreenshotEditHistory()
    private var activeAnnotationID: UUID?
    private var activeStartPoint: CGPoint?
    private var moveOriginal: ScreenshotAnnotation?
    private var moveStartPoint: CGPoint?
    private var didRecordMove = false

    init(document: ScreenshotDocument, initialTool: ScreenshotTool = .select) {
        self.document = document
        self.selectedTool = initialTool
    }

    var scale: CGFloat { document.scale }

    func selectTool(_ tool: ScreenshotTool) {
        guard selectedTool != tool else { return }
        selectedTool = tool
    }

    func selectToolShortcut(_ key: String) -> Bool {
        guard let tool = ScreenshotTool.allCases.first(where: { $0.shortcutKey == key.lowercased() }) else {
            return false
        }
        selectTool(tool)
        return true
    }

    func setColor(_ color: ScreenshotColor) {
        selectedColor = color
        guard let id = selectedAnnotationID,
              let index = document.annotations.firstIndex(where: { $0.id == id }),
              document.annotations[index].color != color else { return }
        recordBeforeChange()
        document.annotations[index].color = color
        publishDocument()
    }

    func setLineWidth(_ width: CGFloat) {
        selectedLineWidth = width
        guard let id = selectedAnnotationID,
              let index = document.annotations.firstIndex(where: { $0.id == id }),
              document.annotations[index].lineWidth != width else { return }
        recordBeforeChange()
        document.annotations[index].lineWidth = width
        publishDocument()
    }

    func select(at point: CGPoint, tolerance: CGFloat) {
        if let index = document.annotations.lastIndex(where: {
            $0.hitTest(point, tolerance: tolerance, scale: document.scale)
        }) {
            let annotation = document.annotations[index]
            selectedAnnotationID = annotation.id
            moveOriginal = annotation
            moveStartPoint = point
            didRecordMove = false
            activeAnnotationID = nil
            activeStartPoint = nil
        } else {
            selectedAnnotationID = nil
            moveOriginal = nil
            moveStartPoint = point
            didRecordMove = false
            activeAnnotationID = nil
            activeStartPoint = nil
        }
    }

    func beginAnnotation(at point: CGPoint) {
        let tool = selectedTool
        let content: ScreenshotAnnotationContent
        switch tool {
        case .rectangle:
            content = .rectangle(CGRect(origin: point, size: .zero))
        case .ellipse:
            content = .ellipse(CGRect(origin: point, size: .zero))
        case .arrow:
            content = .arrow(start: point, end: point)
        case .brush:
            content = .brush(points: [point])
        case .mosaic:
            content = .mosaic(CGRect(origin: point, size: .zero))
        case .select, .text:
            return
        }
        recordBeforeChange()
        let annotation = ScreenshotAnnotation(
            content: content,
            color: selectedColor,
            lineWidth: selectedLineWidth,
            fontSize: 15
        )
        document.annotations.append(annotation)
        selectedAnnotationID = annotation.id
        activeAnnotationID = annotation.id
        activeStartPoint = point
        publishDocument()
    }

    func updateInteraction(at point: CGPoint) {
        if let original = moveOriginal,
           let start = moveStartPoint {
            let delta = CGPoint(x: point.x - start.x, y: point.y - start.y)
            guard abs(delta.x) > 0.01 || abs(delta.y) > 0.01 else { return }
            if !didRecordMove {
                recordBeforeChange()
                didRecordMove = true
            }
            guard let index = document.annotations.firstIndex(where: { $0.id == original.id }) else { return }
            document.annotations[index] = original.translated(by: delta)
            publishDocument()
            return
        }

        guard let activeID = activeAnnotationID,
              let start = activeStartPoint,
              let index = document.annotations.firstIndex(where: { $0.id == activeID }) else { return }

        switch document.annotations[index].content {
        case .rectangle:
            document.annotations[index].content = .rectangle(rect(from: start, to: point))
        case .ellipse:
            document.annotations[index].content = .ellipse(rect(from: start, to: point))
        case .mosaic:
            document.annotations[index].content = .mosaic(rect(from: start, to: point))
        case .arrow:
            document.annotations[index].content = .arrow(start: start, end: point)
        case .brush(var points):
            if let last = points.last,
               hypot(point.x - last.x, point.y - last.y) < 1.5 {
                return
            }
            points.append(point)
            document.annotations[index].content = .brush(points: points)
        case .text:
            break
        }
        publishDocument()
    }

    func endInteraction() {
        if let activeID = activeAnnotationID,
           let index = document.annotations.firstIndex(where: { $0.id == activeID }) {
            let annotation = document.annotations[index]
            var tooSmall = false
            switch annotation.content {
            case .rectangle(let rect), .ellipse(let rect), .mosaic(let rect):
                tooSmall = rect.width < 2 || rect.height < 2
            case .arrow(let start, let end):
                tooSmall = hypot(end.x - start.x, end.y - start.y) < 2
            case .brush(let points):
                tooSmall = points.isEmpty
            case .text:
                tooSmall = false
            }
            if tooSmall {
                document.annotations.remove(at: index)
                if selectedAnnotationID == activeID {
                    selectedAnnotationID = nil
                }
                publishDocument()
            }
        }
        activeAnnotationID = nil
        activeStartPoint = nil
        moveOriginal = nil
        moveStartPoint = nil
        didRecordMove = false
    }

    func addText(origin: CGPoint, string: String) {
        let trimmed = string.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        recordBeforeChange()
        let annotation = ScreenshotAnnotation(
            content: .text(origin: origin, string: string),
            color: selectedColor,
            lineWidth: selectedLineWidth,
            fontSize: 15
        )
        document.annotations.append(annotation)
        selectedAnnotationID = annotation.id
        publishDocument()
    }

    func deleteSelected() {
        guard let id = selectedAnnotationID,
              let index = document.annotations.firstIndex(where: { $0.id == id }) else { return }
        recordBeforeChange()
        document.annotations.remove(at: index)
        selectedAnnotationID = nil
        publishDocument()
    }

    func undo() {
        guard !moveOriginalIsActive else { return }
        guard let previous = history.undo(current: document.annotations) else { return }
        document.annotations = previous
        selectedAnnotationID = nil
        activeAnnotationID = nil
        updateHistoryFlags()
        publishDocument()
    }

    func redo() {
        guard !moveOriginalIsActive else { return }
        guard let next = history.redo(current: document.annotations) else { return }
        document.annotations = next
        selectedAnnotationID = nil
        activeAnnotationID = nil
        updateHistoryFlags()
        publishDocument()
    }

    func annotation(for id: UUID) -> ScreenshotAnnotation? {
        document.annotations.first { $0.id == id }
    }

    private var moveOriginalIsActive: Bool {
        moveOriginal != nil && didRecordMove
    }

    private func recordBeforeChange() {
        history.recordBeforeChange(document.annotations)
        updateHistoryFlags()
    }

    private func updateHistoryFlags() {
        canUndo = history.canUndo
        canRedo = history.canRedo
    }

    private func publishDocument() {
        let updated = document
        document = updated
    }

    private func rect(from start: CGPoint, to end: CGPoint) -> CGRect {
        CGRect(
            x: min(start.x, end.x),
            y: min(start.y, end.y),
            width: abs(end.x - start.x),
            height: abs(end.y - start.y)
        )
    }
}
