import AppKit
import CoreGraphics
import CoreText
import ImageIO
import UniformTypeIdentifiers

enum ScreenshotRenderer {
    /// 把文档按给定的目标矩形绘制到 y 轴向上的 CGContext（NSView 默认上下文）。
    static func draw(document: ScreenshotDocument, in context: CGContext, targetRect: CGRect) {
        guard targetRect.width > 0, targetRect.height > 0 else { return }
        context.saveGState()
        context.interpolationQuality = .high
        context.translateBy(x: targetRect.minX, y: targetRect.minY)
        context.scaleBy(
            x: targetRect.width / document.pixelSize.width,
            y: targetRect.height / document.pixelSize.height
        )
        drawPixelContent(document: document, in: context)
        context.restoreGState()
    }

    /// 在像素坐标系（1 单位 = 1 像素，y 轴向上）中绘制底图和全部标注。
    static func drawPixelContent(document: ScreenshotDocument, in context: CGContext) {
        let size = document.pixelSize
        let imageRect = CGRect(origin: .zero, size: size)
        context.saveGState()
        context.interpolationQuality = .high
        context.draw(document.image, in: imageRect)
        context.restoreGState()

        for annotation in document.annotations {
            draw(annotation, document: document, in: context)
        }
    }

    static func renderCGImage(document: ScreenshotDocument) -> CGImage? {
        let width = max(1, Int(document.pixelSize.width.rounded()))
        let height = max(1, Int(document.pixelSize.height.rounded()))
        let colorSpace = document.image.colorSpace ?? CGColorSpace(name: CGColorSpace.sRGB)!
        guard let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        context.clear(CGRect(x: 0, y: 0, width: width, height: height))
        drawPixelContent(document: document, in: context)
        return context.makeImage()
    }

    static func pngData(document: ScreenshotDocument) -> Data? {
        guard let image = renderCGImage(document: document) else { return nil }
        return pngData(image: image)
    }

    static func pngData(image: CGImage) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(
            data,
            UTType.png.identifier as CFString,
            1,
            nil
        ) else { return nil }
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    static func textSize(string: String, fontSize: CGFloat, scale: CGFloat) -> CGSize {
        guard !string.isEmpty else { return .zero }
        let font = NSFont.systemFont(ofSize: max(1, fontSize * scale))
        let lineHeight = font.ascender - font.descender + font.leading
        var width: CGFloat = 0
        let lines = string.components(separatedBy: "\n")
        for lineString in lines {
            let attributed = NSAttributedString(string: lineString, attributes: [.font: font])
            let line = CTLineCreateWithAttributedString(attributed)
            let lineWidth = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil))
            if lineWidth.isFinite { width = max(width, lineWidth) }
        }
        return CGSize(
            width: max(ceil(width), 1),
            height: max(ceil(lineHeight * CGFloat(max(lines.count, 1))), 1)
        )
    }

    /// 标注在图像像素坐标中的包围盒，用于选择框与命中测试。
    static func boundingBox(for annotation: ScreenshotAnnotation, scale: CGFloat) -> CGRect {
        let padding = max(2, annotation.lineWidth * scale * 0.5)
        switch annotation.content {
        case .rectangle(let rect), .ellipse(let rect), .mosaic(let rect):
            return rect.standardized
        case .arrow(let start, let end):
            let minX = min(start.x, end.x) - padding
            let minY = min(start.y, end.y) - padding
            let maxX = max(start.x, end.x) + padding
            let maxY = max(start.y, end.y) + padding
            return CGRect(x: minX, y: minY, width: maxX - minX, height: maxY - minY)
        case .brush(let points):
            guard let first = points.first else { return .null }
            var minX = first.x, maxX = first.x, minY = first.y, maxY = first.y
            for p in points.dropFirst() {
                minX = min(minX, p.x); maxX = max(maxX, p.x)
                minY = min(minY, p.y); maxY = max(maxY, p.y)
            }
            return CGRect(
                x: minX - padding,
                y: minY - padding,
                width: max(1, maxX - minX + padding * 2),
                height: max(1, maxY - minY + padding * 2)
            )
        case .text(let origin, let string):
            let size = textSize(string: string, fontSize: annotation.fontSize, scale: scale)
            return CGRect(origin: origin, size: size)
        }
    }

    private static func draw(
        _ annotation: ScreenshotAnnotation,
        document: ScreenshotDocument,
        in context: CGContext
    ) {
        let height = document.pixelSize.height
        let scale = document.scale

        func cgPoint(_ point: CGPoint) -> CGPoint {
            CGPoint(x: point.x, y: height - point.y)
        }

        func cgRect(_ rect: CGRect) -> CGRect {
            CGRect(x: rect.minX, y: height - rect.maxY, width: rect.width, height: rect.height)
        }

        context.saveGState()
        defer { context.restoreGState() }
        context.setLineCap(.round)
        context.setLineJoin(.round)
        context.setStrokeColor(annotation.color.cgColor)
        context.setFillColor(annotation.color.cgColor)

        let lineWidth = max(1, annotation.lineWidth * scale)

        switch annotation.content {
        case .rectangle(let rect):
            let target = cgRect(rect.standardized)
            context.setLineWidth(lineWidth)
            context.stroke(target)

        case .ellipse(let rect):
            let target = cgRect(rect.standardized)
            context.setLineWidth(lineWidth)
            context.strokeEllipse(in: target)

        case .arrow(let start, let end):
            let p0 = cgPoint(start)
            let p1 = cgPoint(end)
            let dx = p1.x - p0.x
            let dy = p1.y - p0.y
            let length = hypot(dx, dy)
            guard length > 0.5 else { break }
            let headLength = max(lineWidth * 3.2, length * 0.16)
            let headAngle: CGFloat = .pi / 6.5
            let angle = atan2(dy, dx)
            let left = CGPoint(
                x: p1.x - headLength * cos(angle - headAngle),
                y: p1.y - headLength * sin(angle - headAngle)
            )
            let right = CGPoint(
                x: p1.x - headLength * cos(angle + headAngle),
                y: p1.y - headLength * sin(angle + headAngle)
            )
            context.setLineWidth(lineWidth)
            context.move(to: p0)
            context.addLine(to: p1)
            context.strokePath()
            context.move(to: p1)
            context.addLine(to: left)
            context.addLine(to: right)
            context.closePath()
            context.fillPath()

        case .brush(let points):
            guard let first = points.first else { break }
            context.setLineWidth(lineWidth)
            context.move(to: cgPoint(first))
            if points.count == 1 {
                let p = cgPoint(first)
                context.fillEllipse(in: CGRect(
                    x: p.x - lineWidth / 2,
                    y: p.y - lineWidth / 2,
                    width: lineWidth,
                    height: lineWidth
                ))
            } else {
                for point in points.dropFirst() {
                    context.addLine(to: cgPoint(point))
                }
                context.strokePath()
            }

        case .text(let origin, let string):
            guard !string.isEmpty else { break }
            let fontSize = max(1, annotation.fontSize * scale)
            let font = NSFont.systemFont(ofSize: fontSize)
            let attributes: [NSAttributedString.Key: Any] = [
                .font: font,
                .foregroundColor: annotation.color.nsColor
            ]
            let attributed = NSAttributedString(string: string, attributes: attributes)
            let framesetter = CTFramesetterCreateWithAttributedString(attributed)
            let size = textSize(string: string, fontSize: annotation.fontSize, scale: scale)
            let rect = CGRect(
                x: origin.x,
                y: height - origin.y - size.height,
                width: size.width + 4,
                height: size.height + 4
            )
            let path = CGPath(rect: rect, transform: nil)
            let frame = CTFramesetterCreateFrame(framesetter, CFRange(location: 0, length: 0), path, nil)
            CTFrameDraw(frame, context)

        case .mosaic(let rect):
            drawMosaic(rect: rect.standardized, document: document, in: context, cgRect: cgRect)
        }
    }

    private static func drawMosaic(
        rect: CGRect,
        document: ScreenshotDocument,
        in context: CGContext,
        cgRect: (CGRect) -> CGRect
    ) {
        let clamped = rect.integral.intersection(
            CGRect(origin: .zero, size: document.pixelSize)
        )
        guard clamped.width >= 1, clamped.height >= 1,
              let cropped = document.image.croppingTopLeft(to: clamped) else { return }
        let block = max(6, 8 * document.scale)
        let blockSize = max(1, Int(block.rounded()))
        let smallWidth = max(1, Int((clamped.width / CGFloat(blockSize)).rounded(.up)))
        let smallHeight = max(1, Int((clamped.height / CGFloat(blockSize)).rounded(.up)))
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
        guard let smallContext = CGContext(
            data: nil,
            width: smallWidth,
            height: smallHeight,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return }
        smallContext.interpolationQuality = .medium
        smallContext.draw(cropped, in: CGRect(x: 0, y: 0, width: smallWidth, height: smallHeight))
        guard let smallImage = smallContext.makeImage() else { return }
        context.saveGState()
        context.interpolationQuality = .none
        context.draw(smallImage, in: cgRect(clamped))
        context.restoreGState()
    }
}
