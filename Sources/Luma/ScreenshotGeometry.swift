import AppKit
import CoreGraphics
import ScreenCaptureKit

/// 一次截图选择：屏幕、显示器范围与显示器内的逻辑点矩形（左上原点）。
struct ScreenshotSelection: Equatable {
    let displayID: CGDirectDisplayID
    /// 显示器在 Quartz 全局坐标系（左上原点、单位点）中的范围。
    let displayBounds: CGRect
    /// 选区相对显示器左上角的矩形，单位为逻辑点。
    let localRect: CGRect

    var quartzRect: CGRect {
        CGRect(
            x: displayBounds.minX + localRect.minX,
            y: displayBounds.minY + localRect.minY,
            width: localRect.width,
            height: localRect.height
        )
    }

    var pixelSize: CGSize {
        CGSize(
            width: (localRect.width * ScreenshotGeometry.displayScale(for: displayID)).rounded(),
            height: (localRect.height * ScreenshotGeometry.displayScale(for: displayID)).rounded()
        )
    }

    static func fullDisplay(_ displayID: CGDirectDisplayID, bounds: CGRect) -> ScreenshotSelection {
        ScreenshotSelection(
            displayID: displayID,
            displayBounds: bounds,
            localRect: CGRect(origin: .zero, size: bounds.size)
        )
    }
}

enum ScreenshotGeometry {
    static func displayID(for screen: NSScreen) -> CGDirectDisplayID? {
        (screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?.uint32Value
    }

    static func screen(
        for displayID: CGDirectDisplayID,
        screens: [NSScreen] = NSScreen.screens
    ) -> NSScreen? {
        screens.first { self.displayID(for: $0) == displayID }
    }

    static func displayBounds(for screen: NSScreen) -> CGRect {
        if let id = displayID(for: screen) {
            return CGDisplayBounds(id)
        }
        // 回退：AppKit 屏幕坐标（左下原点）转 Quartz 全局坐标（左上原点）。
        let mainHeight = screensMainHeight(screens: NSScreen.screens)
        return CGRect(
            x: screen.frame.minX,
            y: mainHeight - screen.frame.maxY,
            width: screen.frame.width,
            height: screen.frame.height
        )
    }

    private static func screensMainHeight(screens: [NSScreen]) -> CGFloat {
        let main = screens.first { $0.frame.origin == .zero } ?? screens.first
        return main?.frame.height ?? 0
    }

    /// 显示器当前像素缩放（像素 / 逻辑点）。
    static func displayScale(for displayID: CGDirectDisplayID) -> CGFloat {
        let bounds = CGDisplayBounds(displayID)
        guard bounds.width > 0 else { return 1 }
        return CGFloat(CGDisplayPixelsWide(displayID)) / bounds.width
    }

    /// 显示器逻辑点尺寸。
    static func displayPointSize(for displayID: CGDirectDisplayID) -> CGSize {
        CGDisplayBounds(displayID).size
    }

    /// 显示器内逻辑点矩形转图像像素裁剪矩形。
    static func cropRect(
        localRectPoints: CGRect,
        displayBoundsPoints: CGRect,
        imageSize: CGSize
    ) -> CGRect {
        guard displayBoundsPoints.width > 0, displayBoundsPoints.height > 0 else {
            return CGRect(origin: .zero, size: imageSize)
        }
        let sx = imageSize.width / displayBoundsPoints.width
        let sy = imageSize.height / displayBoundsPoints.height
        let raw = CGRect(
            x: localRectPoints.minX * sx,
            y: localRectPoints.minY * sy,
            width: localRectPoints.width * sx,
            height: localRectPoints.height * sy
        )
        let integral = raw.integral
        let bounds = CGRect(origin: .zero, size: imageSize)
        let clipped = integral.intersection(bounds)
        return clipped.isNull || clipped.isEmpty ? bounds : clipped
    }

    /// Quartz 全局点转显示器内逻辑点。
    static func localPoint(fromQuartz point: CGPoint, displayBounds: CGRect) -> CGPoint {
        CGPoint(x: point.x - displayBounds.minX, y: point.y - displayBounds.minY)
    }

    static func screen(
        containingQuartzRect rect: CGRect,
        screens: [NSScreen] = NSScreen.screens
    ) -> NSScreen? {
        screens.max { lhs, rhs in
            let lhsArea = displayBounds(for: lhs).intersection(rect)
            let rhsArea = displayBounds(for: rhs).intersection(rect)
            let lhsValue = lhsArea.isNull ? 0 : lhsArea.width * lhsArea.height
            let rhsValue = rhsArea.isNull ? 0 : rhsArea.width * rhsArea.height
            return lhsValue < rhsValue
        }
    }

    static func contains(point: CGPoint, in rect: CGRect, tolerance: CGFloat = 0) -> Bool {
        rect.insetBy(dx: -tolerance, dy: -tolerance).contains(point)
    }

    static func distance(from point: CGPoint, toSegment start: CGPoint, _ end: CGPoint) -> CGFloat {
        let dx = end.x - start.x
        let dy = end.y - start.y
        let lengthSquared = dx * dx + dy * dy
        guard lengthSquared > 0 else { return hypot(point.x - start.x, point.y - start.y) }
        let t = max(0, min(1, ((point.x - start.x) * dx + (point.y - start.y) * dy) / lengthSquared))
        let projection = CGPoint(x: start.x + t * dx, y: start.y + t * dy)
        return hypot(point.x - projection.x, point.y - projection.y)
    }
}

extension CGImage {
    /// 裁剪到像素矩形（左上原点）；越界返回 nil。
    func croppingTopLeft(to rect: CGRect) -> CGImage? {
        let integral = rect.integral.intersection(CGRect(x: 0, y: 0, width: width, height: height))
        guard !integral.isNull, integral.width >= 1, integral.height >= 1 else { return nil }
        return cropping(to: integral)
    }
}
