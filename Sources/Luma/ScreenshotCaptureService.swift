import CoreGraphics
import Foundation
import ScreenCaptureKit

struct CapturedScreenshot {
    let image: CGImage
    /// 像素 / 逻辑点。
    let pixelScale: CGFloat
}

struct ScreenshotWindowCandidate {
    let window: SCWindow
    /// Quartz 全局点坐标（左上原点）。
    let frame: CGRect
    let ownerName: String
    let title: String
}

enum ScreenshotCaptureError: LocalizedError {
    case permissionDenied
    case displayNotFound
    case windowNotFound
    case emptyImage
    case captureFailed(String)

    var errorDescription: String? {
        switch self {
        case .permissionDenied:
            L10n.text(
                "没有屏幕录制权限，请在系统设置中允许 Luma 录制屏幕。",
                "Screen Recording permission is required. Allow Luma in System Settings."
            )
        case .displayNotFound:
            L10n.text("找不到要截取的显示器。", "The display to capture could not be found.")
        case .windowNotFound:
            L10n.text("窗口已关闭或无法截取。", "The window was closed or cannot be captured.")
        case .emptyImage:
            L10n.text("截屏没有得到图像。", "The capture produced no image.")
        case .captureFailed(let message):
            L10n.text("截屏失败：\(message)", "Capture failed: \(message)")
        }
    }
}

final class ScreenshotCaptureService {
    static func hasScreenRecordingPermission() -> Bool {
        CGPreflightScreenCaptureAccess()
    }

    @discardableResult
    static func requestScreenRecordingPermission() -> Bool {
        CGRequestScreenCaptureAccess()
    }

    func windowCandidates() async throws -> [ScreenshotWindowCandidate] {
        let content = try await shareableContent()
        let ownPID = ProcessInfo.processInfo.processIdentifier
        let byID = Dictionary(content.windows.map { ($0.windowID, $0) }, uniquingKeysWith: { _, latest in latest })
        var candidates: [ScreenshotWindowCandidate] = []
        var seen = Set<CGWindowID>()

        if let infoList = CGWindowListCopyWindowInfo(
            [.optionOnScreenOnly, .excludeDesktopElements],
            kCGNullWindowID
        ) as? [[String: Any]] {
            for info in infoList {
                guard let idNumber = info[kCGWindowNumber as String] as? NSNumber else { continue }
                let windowID = idNumber.uint32Value
                guard !seen.contains(windowID),
                      let ownerPID = (info[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value,
                      ownerPID != ownPID,
                      let layer = (info[kCGWindowLayer as String] as? NSNumber)?.intValue,
                      layer == 0,
                      let alpha = (info[kCGWindowAlpha as String] as? NSNumber)?.doubleValue,
                      alpha > 0.01,
                      let boundsDictionary = info[kCGWindowBounds as String] as? NSDictionary,
                      let bounds = CGRect(dictionaryRepresentation: boundsDictionary as CFDictionary),
                      bounds.width >= 24,
                      bounds.height >= 24,
                      let window = byID[windowID] else { continue }
                let owner = window.owningApplication?.applicationName
                    ?? (info[kCGWindowOwnerName as String] as? String)
                    ?? ""
                let title = window.title ?? (info[kCGWindowName as String] as? String) ?? ""
                seen.insert(windowID)
                candidates.append(ScreenshotWindowCandidate(
                    window: window,
                    frame: window.frame,
                    ownerName: owner,
                    title: title
                ))
            }
        }

        if candidates.isEmpty {
            // 回退：直接使用 ScreenCaptureKit 的窗口列表（顺序不保证，但保证可用）。
            for window in content.windows where window.isOnScreen
                && window.windowLayer == 0
                && window.frame.width >= 24
                && window.frame.height >= 24
                && window.owningApplication?.processID != ownPID
                && !seen.contains(window.windowID) {
                seen.insert(window.windowID)
                candidates.append(ScreenshotWindowCandidate(
                    window: window,
                    frame: window.frame,
                    ownerName: window.owningApplication?.applicationName ?? "",
                    title: window.title ?? ""
                ))
            }
        }
        return candidates
    }

    func captureDisplay(displayID: CGDirectDisplayID) async throws -> CapturedScreenshot {
        let content = try await shareableContent()
        guard let display = content.displays.first(where: { $0.displayID == displayID }) else {
            throw ScreenshotCaptureError.displayNotFound
        }
        let ownWindows = content.windows.filter {
            $0.owningApplication?.processID == ProcessInfo.processInfo.processIdentifier
        }
        let filter = SCContentFilter(display: display, excludingWindows: ownWindows)
        let scale = max(CGFloat(filter.pointPixelScale), 0.5)
        let configuration = SCStreamConfiguration()
        configuration.width = max(1, Int((display.frame.width * scale).rounded()))
        configuration.height = max(1, Int((display.frame.height * scale).rounded()))
        configuration.showsCursor = false
        configuration.capturesAudio = false
        configuration.captureResolution = .best
        let image = try await captureImage(filter: filter, configuration: configuration)
        let actualScale = display.frame.width > 0 ? CGFloat(image.width) / display.frame.width : scale
        return CapturedScreenshot(image: image, pixelScale: actualScale)
    }

    /// 一次性区域截图：整屏截图后精确裁剪，保证不同显示器上坐标一致。
    func captureRegion(
        displayID: CGDirectDisplayID,
        localRectPoints: CGRect
    ) async throws -> CapturedScreenshot {
        let content = try await shareableContent()
        guard let display = content.displays.first(where: { $0.displayID == displayID }) else {
            throw ScreenshotCaptureError.displayNotFound
        }
        let ownWindows = content.windows.filter {
            $0.owningApplication?.processID == ProcessInfo.processInfo.processIdentifier
        }
        let filter = SCContentFilter(display: display, excludingWindows: ownWindows)
        let full = try await captureDisplayWith(display: display, filter: filter)
        let scale = display.frame.width > 0 ? CGFloat(full.width) / display.frame.width : 1
        let crop = ScreenshotGeometry.cropRect(
            localRectPoints: localRectPoints,
            displayBoundsPoints: display.frame,
            imageSize: CGSize(width: full.width, height: full.height)
        )
        guard let cropped = full.croppingTopLeft(to: crop) else {
            throw ScreenshotCaptureError.emptyImage
        }
        return CapturedScreenshot(image: cropped, pixelScale: scale)
    }

    /// 滚动截图的逐帧区域截图：优先用 sourceRect 只抓选区，失败时回退整屏裁剪。
    func captureRegionFast(
        displayID: CGDirectDisplayID,
        localRectPoints: CGRect
    ) async throws -> CapturedScreenshot {
        let content = try await shareableContent()
        guard let display = content.displays.first(where: { $0.displayID == displayID }) else {
            throw ScreenshotCaptureError.displayNotFound
        }
        let ownWindows = content.windows.filter {
            $0.owningApplication?.processID == ProcessInfo.processInfo.processIdentifier
        }
        let filter = SCContentFilter(display: display, excludingWindows: ownWindows)
        let scale = max(CGFloat(filter.pointPixelScale), 0.5)
        let expectedWidth = max(1, Int((localRectPoints.width * scale).rounded()))
        let expectedHeight = max(1, Int((localRectPoints.height * scale).rounded()))

        let configuration = SCStreamConfiguration()
        configuration.sourceRect = localRectPoints
        configuration.width = expectedWidth
        configuration.height = expectedHeight
        configuration.showsCursor = false
        configuration.capturesAudio = false
        configuration.captureResolution = .best
        do {
            let image = try await captureImage(filter: filter, configuration: configuration)
            if abs(image.width - expectedWidth) <= 2, abs(image.height - expectedHeight) <= 2 {
                let actualScale = localRectPoints.width > 0
                    ? CGFloat(image.width) / localRectPoints.width
                    : scale
                return CapturedScreenshot(image: image, pixelScale: actualScale)
            }
        } catch {
            // 某些系统版本/显示器上 sourceRect 截图失败时回退到整屏裁剪。
        }

        return try await captureRegion(displayID: displayID, localRectPoints: localRectPoints)
    }

    func captureWindow(_ window: SCWindow) async throws -> CapturedScreenshot {
        guard window.frame.width >= 1, window.frame.height >= 1 else {
            throw ScreenshotCaptureError.windowNotFound
        }
        let filter = SCContentFilter(desktopIndependentWindow: window)
        let scale = max(CGFloat(filter.pointPixelScale), 0.5)
        let configuration = SCStreamConfiguration()
        configuration.width = max(1, Int((window.frame.width * scale).rounded()))
        configuration.height = max(1, Int((window.frame.height * scale).rounded()))
        configuration.showsCursor = false
        configuration.capturesAudio = false
        configuration.captureResolution = .best
        configuration.scalesToFit = true
        configuration.ignoreShadowsSingleWindow = true
        let image = try await captureImage(filter: filter, configuration: configuration)
        return CapturedScreenshot(image: image, pixelScale: scale)
    }

    // MARK: - Private

    private func shareableContent() async throws -> SCShareableContent {
        do {
            return try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        } catch {
            let nsError = error as NSError
            if nsError.domain == SCStreamErrorDomain,
               nsError.code == SCStreamError.userDeclined.rawValue {
                throw ScreenshotCaptureError.permissionDenied
            }
            throw ScreenshotCaptureError.captureFailed(error.localizedDescription)
        }
    }

    private func captureDisplayWith(
        display: SCDisplay,
        filter: SCContentFilter
    ) async throws -> CGImage {
        let scale = max(CGFloat(filter.pointPixelScale), 0.5)
        let configuration = SCStreamConfiguration()
        configuration.width = max(1, Int((display.frame.width * scale).rounded()))
        configuration.height = max(1, Int((display.frame.height * scale).rounded()))
        configuration.showsCursor = false
        configuration.capturesAudio = false
        configuration.captureResolution = .best
        return try await captureImage(filter: filter, configuration: configuration)
    }

    private func captureImage(
        filter: SCContentFilter,
        configuration: SCStreamConfiguration
    ) async throws -> CGImage {
        try await withCheckedThrowingContinuation { continuation in
            SCScreenshotManager.captureImage(
                contentFilter: filter,
                configuration: configuration
            ) { image, error in
                if let error {
                    let nsError = error as NSError
                    if nsError.domain == SCStreamErrorDomain,
                       nsError.code == SCStreamError.userDeclined.rawValue {
                        continuation.resume(throwing: ScreenshotCaptureError.permissionDenied)
                    } else {
                        continuation.resume(throwing: ScreenshotCaptureError.captureFailed(error.localizedDescription))
                    }
                } else if let image {
                    continuation.resume(returning: image)
                } else {
                    continuation.resume(throwing: ScreenshotCaptureError.emptyImage)
                }
            }
        }
    }
}
