import CoreGraphics
import Foundation
import Testing

@testable import Luma

@Suite
struct ScreenshotCoreTests {
    @Test
    func cropRectMapsDisplayPointsToPixels() {
        let bounds = CGRect(x: -1440, y: 0, width: 1440, height: 900)
        let imageSize = CGSize(width: 2880, height: 1800)
        let local = CGRect(x: 100, y: 50, width: 300, height: 200)
        let crop = ScreenshotGeometry.cropRect(
            localRectPoints: local,
            displayBoundsPoints: bounds,
            imageSize: imageSize
        )
        #expect(crop == CGRect(x: 200, y: 100, width: 600, height: 400))

        let clamped = ScreenshotGeometry.cropRect(
            localRectPoints: CGRect(x: 1400, y: 850, width: 200, height: 200),
            displayBoundsPoints: bounds,
            imageSize: imageSize
        )
        #expect(clamped.maxX <= imageSize.width)
        #expect(clamped.maxY <= imageSize.height)
        #expect(clamped.width > 0 && clamped.height > 0)
    }

    @Test
    func selectionQuartzRectAndPixelSize() {
        let selection = ScreenshotSelection(
            displayID: CGMainDisplayID(),
            displayBounds: CGRect(x: 0, y: 0, width: 1440, height: 900),
            localRect: CGRect(x: 10, y: 20, width: 100, height: 50)
        )
        #expect(selection.quartzRect == CGRect(x: 10, y: 20, width: 100, height: 50))
        #expect(selection.pixelSize.width > 0)
    }

    @Test
    func annotationHitTestAndTranslation() {
        let rectAnnotation = ScreenshotAnnotation(
            content: .rectangle(CGRect(x: 10, y: 10, width: 100, height: 60)),
            color: .red,
            lineWidth: 4
        )
        #expect(rectAnnotation.hitTest(CGPoint(x: 50, y: 40), tolerance: 2, scale: 2))
        #expect(!rectAnnotation.hitTest(CGPoint(x: 300, y: 300), tolerance: 2, scale: 2))
        let moved = rectAnnotation.translated(by: CGPoint(x: 5, y: -3))
        #expect(moved.content == .rectangle(CGRect(x: 15, y: 7, width: 100, height: 60)))

        let arrow = ScreenshotAnnotation(
            content: .arrow(start: CGPoint(x: 0, y: 0), end: CGPoint(x: 100, y: 0)),
            color: .red,
            lineWidth: 4
        )
        #expect(arrow.hitTest(CGPoint(x: 50, y: 2), tolerance: 2, scale: 1))
        #expect(!arrow.hitTest(CGPoint(x: 50, y: 30), tolerance: 2, scale: 1))
    }

    @Test
    func rendererExportsNativePixelPNG() throws {
        let width = 120
        let height = 80
        let context = try #require(CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB)!,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        context.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let base = try #require(context.makeImage())

        var document = ScreenshotDocument(image: base, scale: 2)
        document.annotations = [
            ScreenshotAnnotation(
                content: .rectangle(CGRect(x: 10, y: 10, width: 40, height: 30)),
                color: .red,
                lineWidth: 4
            ),
            ScreenshotAnnotation(
                content: .text(origin: CGPoint(x: 12, y: 48), string: "测试"),
                color: .blue,
                lineWidth: 4,
                fontSize: 14
            ),
            ScreenshotAnnotation(
                content: .mosaic(CGRect(x: 60, y: 20, width: 40, height: 30)),
                color: .black,
                lineWidth: 4
            )
        ]
        let rendered = try #require(ScreenshotRenderer.renderCGImage(document: document))
        #expect(rendered.width == width)
        #expect(rendered.height == height)
        let data = try #require(ScreenshotRenderer.pngData(document: document))
        #expect(data.count > 8)
        let box = ScreenshotRenderer.boundingBox(for: document.annotations[1], scale: 2)
        #expect(box.width > 0 && box.height > 0)
    }

    @Test
    @MainActor
    func editorModelSupportsUndoRedoAndText() {
        let image = makeTestImage(width: 200, height: 120)
        let document = ScreenshotDocument(image: image, scale: 2)
        let model = ScreenshotEditorModel(document: document)

        model.selectTool(.rectangle)
        model.beginAnnotation(at: CGPoint(x: 10, y: 10))
        model.updateInteraction(at: CGPoint(x: 80, y: 60))
        model.endInteraction()
        #expect(model.document.annotations.count == 1)

        model.undo()
        #expect(model.document.annotations.isEmpty)
        #expect(model.canRedo)

        model.redo()
        #expect(model.document.annotations.count == 1)

        model.selectTool(.text)
        model.addText(origin: CGPoint(x: 20, y: 20), string: "hello")
        #expect(model.document.annotations.count == 2)

        let id = model.document.annotations[1].id
        model.selectTool(.select)
        model.select(at: CGPoint(x: 25, y: 25), tolerance: 10)
        #expect(model.selectedAnnotationID == id)
        model.deleteSelected()
        #expect(model.document.annotations.count == 1)
    }

    private func makeTestImage(width: Int, height: Int) -> CGImage {
        let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB)!,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        context.setFillColor(red: 0.9, green: 0.9, blue: 0.9, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()!
    }
}
