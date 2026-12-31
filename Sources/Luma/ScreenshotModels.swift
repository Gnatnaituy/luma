import AppKit
import CoreGraphics
import Foundation

struct ScreenshotColor: Equatable, Codable {
    let red: CGFloat
    let green: CGFloat
    let blue: CGFloat
    let alpha: CGFloat

    init(red: CGFloat, green: CGFloat, blue: CGFloat, alpha: CGFloat = 1) {
        self.red = red
        self.green = green
        self.blue = blue
        self.alpha = alpha
    }

    var cgColor: CGColor {
        CGColor(srgbRed: red, green: green, blue: blue, alpha: alpha)
    }

    var nsColor: NSColor {
        NSColor(srgbRed: red, green: green, blue: blue, alpha: alpha)
    }

    static let red = ScreenshotColor(red: 0.94, green: 0.24, blue: 0.24)
    static let yellow = ScreenshotColor(red: 0.98, green: 0.78, blue: 0.16)
    static let blue = ScreenshotColor(red: 0.18, green: 0.48, blue: 0.96)
    static let green = ScreenshotColor(red: 0.16, green: 0.70, blue: 0.38)
    static let black = ScreenshotColor(red: 0.08, green: 0.08, blue: 0.09)
    static let white = ScreenshotColor(red: 0.98, green: 0.98, blue: 0.98)

    static let palette: [ScreenshotColor] = [.red, .yellow, .blue, .green, .black, .white]
}

enum ScreenshotTool: String, CaseIterable, Identifiable {
    case select
    case rectangle
    case ellipse
    case arrow
    case brush
    case text
    case mosaic

    var id: String { rawValue }

    var title: String {
        switch self {
        case .select: L10n.text("选择", "Select")
        case .rectangle: L10n.text("矩形", "Rectangle")
        case .ellipse: L10n.text("椭圆", "Ellipse")
        case .arrow: L10n.text("箭头", "Arrow")
        case .brush: L10n.text("画笔", "Brush")
        case .text: L10n.text("文字", "Text")
        case .mosaic: L10n.text("马赛克", "Mosaic")
        }
    }

    var symbol: String {
        switch self {
        case .select: "cursorarrow"
        case .rectangle: "rectangle"
        case .ellipse: "oval"
        case .arrow: "arrow.up.right"
        case .brush: "pencil.tip"
        case .text: "character.cursor.ibeam"
        case .mosaic: "square.grid.3x3.fill"
        }
    }

    var shortcutKey: String {
        switch self {
        case .select: "v"
        case .rectangle: "r"
        case .ellipse: "o"
        case .arrow: "a"
        case .brush: "p"
        case .text: "t"
        case .mosaic: "m"
        }
    }
}

enum ScreenshotLineWidth: CGFloat, CaseIterable, Identifiable {
    case thin = 2
    case medium = 4
    case thick = 7

    var id: CGFloat { rawValue }

    var title: String {
        switch self {
        case .thin: L10n.text("细", "Thin")
        case .medium: L10n.text("中", "Medium")
        case .thick: L10n.text("粗", "Thick")
        }
    }
}

enum ScreenshotAnnotationContent: Equatable {
    case rectangle(CGRect)
    case ellipse(CGRect)
    case arrow(start: CGPoint, end: CGPoint)
    case brush(points: [CGPoint])
    case text(origin: CGPoint, string: String)
    case mosaic(CGRect)

    var isText: Bool {
        if case .text = self { return true }
        return false
    }
}

struct ScreenshotAnnotation: Identifiable, Equatable {
    let id: UUID
    var content: ScreenshotAnnotationContent
    var color: ScreenshotColor
    /// 逻辑点，渲染时乘以文档 scale。
    var lineWidth: CGFloat
    /// 逻辑点，文字与马赛克块大小使用。
    var fontSize: CGFloat

    init(
        id: UUID = UUID(),
        content: ScreenshotAnnotationContent,
        color: ScreenshotColor,
        lineWidth: CGFloat,
        fontSize: CGFloat = 15
    ) {
        self.id = id
        self.content = content
        self.color = color
        self.lineWidth = lineWidth
        self.fontSize = fontSize
    }

    func translated(by delta: CGPoint) -> ScreenshotAnnotation {
        var copy = self
        switch content {
        case .rectangle(let rect):
            copy.content = .rectangle(rect.offsetBy(dx: delta.x, dy: delta.y))
        case .ellipse(let rect):
            copy.content = .ellipse(rect.offsetBy(dx: delta.x, dy: delta.y))
        case .arrow(let start, let end):
            copy.content = .arrow(
                start: CGPoint(x: start.x + delta.x, y: start.y + delta.y),
                end: CGPoint(x: end.x + delta.x, y: end.y + delta.y)
            )
        case .brush(let points):
            copy.content = .brush(points: points.map {
                CGPoint(x: $0.x + delta.x, y: $0.y + delta.y)
            })
        case .text(let origin, let string):
            copy.content = .text(
                origin: CGPoint(x: origin.x + delta.x, y: origin.y + delta.y),
                string: string
            )
        case .mosaic(let rect):
            copy.content = .mosaic(rect.offsetBy(dx: delta.x, dy: delta.y))
        }
        return copy
    }

    func hitTest(_ point: CGPoint, tolerance: CGFloat, scale: CGFloat) -> Bool {
        switch content {
        case .rectangle(let rect), .ellipse(let rect), .mosaic(let rect):
            if rect.contains(point) { return true }
            let expanded = rect.insetBy(dx: -tolerance, dy: -tolerance)
            return expanded.contains(point)
        case .arrow(let start, let end):
            return ScreenshotGeometry.distance(from: point, toSegment: start, end)
                <= max(tolerance, lineWidth * scale)
        case .brush(let points):
            guard !points.isEmpty else { return false }
            if points.count == 1 {
                let p = points[0]
                return hypot(point.x - p.x, point.y - p.y) <= max(tolerance, lineWidth * scale)
            }
            for index in 1..<points.count {
                if ScreenshotGeometry.distance(from: point, toSegment: points[index - 1], points[index])
                    <= max(tolerance, lineWidth * scale) {
                    return true
                }
            }
            return false
        case .text(let origin, let string):
            let size = ScreenshotRenderer.textSize(string: string, fontSize: fontSize, scale: scale)
            let rect = CGRect(origin: origin, size: size)
            return rect.insetBy(dx: -tolerance, dy: -tolerance).contains(point)
        }
    }
}

struct ScreenshotDocument {
    let image: CGImage
    let pixelSize: CGSize
    /// 每个逻辑点对应的像素数（Retina 通常为 2）。
    let scale: CGFloat
    var annotations: [ScreenshotAnnotation]

    init(image: CGImage, scale: CGFloat, annotations: [ScreenshotAnnotation] = []) {
        self.image = image
        self.pixelSize = CGSize(width: image.width, height: image.height)
        self.scale = max(scale, 0.5)
        self.annotations = annotations
    }

    var logicalSize: CGSize {
        CGSize(width: pixelSize.width / scale, height: pixelSize.height / scale)
    }
}

/// 截图编辑器的撤销/重做历史（保存标注数组快照）。
struct ScreenshotEditHistory {
    private(set) var undoStack: [[ScreenshotAnnotation]] = []
    private(set) var redoStack: [[ScreenshotAnnotation]] = []

    var canUndo: Bool { !undoStack.isEmpty }
    var canRedo: Bool { !redoStack.isEmpty }

    mutating func recordBeforeChange(_ annotations: [ScreenshotAnnotation]) {
        undoStack.append(annotations)
        if undoStack.count > 100 { undoStack.removeFirst() }
        redoStack.removeAll()
    }

    mutating func undo(current: [ScreenshotAnnotation]) -> [ScreenshotAnnotation]? {
        guard let previous = undoStack.popLast() else { return nil }
        redoStack.append(current)
        return previous
    }

    mutating func redo(current: [ScreenshotAnnotation]) -> [ScreenshotAnnotation]? {
        guard let next = redoStack.popLast() else { return nil }
        undoStack.append(current)
        return next
    }
}
