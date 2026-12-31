import CoreGraphics
import Foundation
import Testing

@testable import Luma

@Suite
struct ScreenshotScrollStitcherTests {
    // MARK: - Helpers

    private func makeTallPixels(width: Int, height: Int, seed: UInt32 = 1) -> [UInt8] {
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        for y in 0..<height {
            for x in 0..<width {
                var value = seed
                    &+ UInt32(x) &* 73856093
                    &+ UInt32(y) &* 19349663
                    &+ UInt32((x &* 31) ^ (y &* 17)) &* 83492791
                value ^= value >> 13
                value = value &* 1_274_126_177
                value ^= value >> 16
                let offset = (y * width + x) * 4
                pixels[offset] = UInt8(truncatingIfNeeded: value)
                pixels[offset + 1] = UInt8(truncatingIfNeeded: value >> 8)
                pixels[offset + 2] = UInt8(truncatingIfNeeded: value >> 16)
                pixels[offset + 3] = 255
            }
        }
        return pixels
    }

    private func makeFrame(
        width: Int,
        height: Int,
        tallPixels: [UInt8],
        tallHeight: Int,
        offset: Int
    ) -> ScrollFrame {
        let rowBytes = width * 4
        let start = offset * rowBytes
        let end = start + height * rowBytes
        precondition(offset >= 0 && end <= tallPixels.count)
        return ScrollFrame(
            width: width,
            height: height,
            pixels: Array(tallPixels[start..<end])
        )
    }

    private func expectedRows(
        width: Int,
        pixels: [UInt8],
        from startRow: Int,
        count: Int
    ) -> [UInt8] {
        let rowBytes = width * 4
        let start = startRow * rowBytes
        return Array(pixels[start..<(start + count * rowBytes)])
    }

    private func framePixels(of image: CGImage?) -> [UInt8]? {
        guard let image, let frame = ScrollFrameConverter.makeFrame(from: image) else { return nil }
        return frame.pixels
    }

    // MARK: - Normal stitching

    @Test
    func appendsDownwardScrollingFrames() throws {
        let width = 48
        let height = 120
        let tallHeight = 600
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        var outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0))
        #expect(outcome == .appended(stitchedHeight: 120))
        #expect(stitcher.stitchedHeight == 120)
        #expect(!stitcher.isPaused)

        outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 20))
        #expect(outcome == .appended(stitchedHeight: 140))
        #expect(stitcher.stitchedHeight == 140)

        outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 45))
        #expect(outcome == .appended(stitchedHeight: 165))

        outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 80))
        #expect(outcome == .appended(stitchedHeight: 200))

        let image = try #require(stitcher.makeImage())
        #expect(image.width == width)
        #expect(image.height == 200)
        let expected = expectedRows(width: width, pixels: tall, from: 0, count: 200)
        #expect(framePixels(of: image) == expected)
    }

    @Test
    func unchangedFrameIsIgnored() throws {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)
        let frame = makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 25)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(frame) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(frame) == .unchanged)
        #expect(stitcher.ingest(frame) == .unchanged)
        #expect(stitcher.stitchedHeight == 100)
        #expect(!stitcher.isPaused)

        let image = try #require(stitcher.makeImage())
        #expect(image.height == 100)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 25, count: 100))
    }

    @Test
    func resumesAfterPauseWhenScrollContinuesFromLastAcceptedFrame() {
        let width = 32
        let height = 90
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight, seed: 1)
        let other = makeTallPixels(width: width, height: tallHeight, seed: 999)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 90))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 30)) == .appended(stitchedHeight: 120))

        let pausedOutcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: other, tallHeight: tallHeight, offset: 30))
        #expect(pausedOutcome == .paused(.unexpectedChange))
        #expect(stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 120)

        let resumedOutcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 60))
        #expect(resumedOutcome == .appended(stitchedHeight: 150))
        #expect(!stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 150)
    }

    // MARK: - Paused / rejected frames

    @Test
    func insufficientOverlapPauses() {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 100))

        // 只余 10 行重叠，低于最小重叠要求。
        let outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 90))
        #expect(outcome == .paused(.insufficientOverlap))
        #expect(stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 100)
    }

    @Test
    func unexpectedContentChangePauses() {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight, seed: 1)
        let other = makeTallPixels(width: width, height: tallHeight, seed: 2)

        var stitcher = ScrollStitcher()
        _ = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0))

        let outcome = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: other, tallHeight: tallHeight, offset: 0))
        #expect(outcome == .paused(.unexpectedChange))
        #expect(stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 100)
    }

    @Test
    func prependsUpwardScrollingFrames() throws {
        let width = 36
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 40)) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 20)) == .appended(stitchedHeight: 120))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 140))
        #expect(!stitcher.isPaused)

        let image = try #require(stitcher.makeImage())
        #expect(image.width == width)
        #expect(image.height == 140)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 0, count: 140))
    }

    @Test
    func movingBackAndForthInsideCapturedAreaKeepsResult() throws {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 30)) == .appended(stitchedHeight: 130))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 10)) == .moved(stitchedHeight: 130))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 50)) == .appended(stitchedHeight: 150))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 30)) == .moved(stitchedHeight: 150))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 70)) == .appended(stitchedHeight: 170))
        #expect(!stitcher.isPaused)

        let image = try #require(stitcher.makeImage())
        #expect(image.height == 170)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 0, count: 170))
    }

    @Test
    func repeatedScrollingBeyondTopAndBottomGrowsBothSides() throws {
        let width = 36
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 40)) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 20)) == .appended(stitchedHeight: 120))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 40)) == .moved(stitchedHeight: 120))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 140))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 60)) == .appended(stitchedHeight: 160))

        let image = try #require(stitcher.makeImage())
        #expect(image.height == 160)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 0, count: 160))
    }

    @Test
    func stickyHeaderAndFooterSurviveUpwardScroll() throws {
        let width = 40
        let height = 120
        let top = 12
        let bottom = 8
        let contentPerFrame = height - top - bottom
        let tallHeight = 500
        let contentTall = makeTallPixels(width: width, height: tallHeight, seed: 5)
        let header = makeTallPixels(width: width, height: top, seed: 101)
        let footer = makeTallPixels(width: width, height: bottom, seed: 202)
        let rowBytes = width * 4

        func makeStickyFrame(offset: Int) -> ScrollFrame {
            var pixels = [UInt8]()
            pixels.reserveCapacity(width * height * 4)
            pixels.append(contentsOf: header)
            let contentStart = offset * rowBytes
            let contentEnd = contentStart + contentPerFrame * rowBytes
            pixels.append(contentsOf: contentTall[contentStart..<contentEnd])
            pixels.append(contentsOf: footer)
            return ScrollFrame(width: width, height: height, pixels: pixels)
        }

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeStickyFrame(offset: 40)) == .appended(stitchedHeight: height))
        #expect(stitcher.ingest(makeStickyFrame(offset: 20)) == .appended(stitchedHeight: height + 20))
        #expect(stitcher.stitchedHeight == height + 20)

        let image = try #require(stitcher.makeImage())
        var expected = [UInt8]()
        expected.reserveCapacity((height + 20) * rowBytes)
        expected.append(contentsOf: header)
        expected.append(contentsOf: contentTall[(20 * rowBytes)..<((20 + contentPerFrame + 20) * rowBytes)])
        expected.append(contentsOf: footer)
        #expect(framePixels(of: image) == expected)
    }

    @Test
    func upwardPrependRespectsMaximumHeight() throws {
        let width = 36
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher(maximumHeight: 130)
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 40)) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 20)) == .appended(stitchedHeight: 120))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .limitReached)
        #expect(stitcher.stitchedHeight == 120)
        let image = try #require(stitcher.makeImage())
        #expect(image.height == 120)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 20, count: 120))
    }

    @Test
    func horizontalScrollPauses() throws {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        let original = makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 40)
        _ = stitcher.ingest(original)

        // 将每一行循环左移 12 像素，模拟纯横向滚动。
        let rowBytes = width * 4
        let shift = 12
        var shifted = original.pixels
        for row in 0..<height {
            let base = row * rowBytes
            let copy = Array(original.pixels[base..<(base + rowBytes)])
            for x in 0..<width {
                let source = (x + shift) % width
                let destination = base + x * 4
                let sourceOffset = source * 4
                shifted[destination] = copy[sourceOffset]
                shifted[destination + 1] = copy[sourceOffset + 1]
                shifted[destination + 2] = copy[sourceOffset + 2]
                shifted[destination + 3] = copy[sourceOffset + 3]
            }
        }
        let outcome = stitcher.ingest(ScrollFrame(width: width, height: height, pixels: shifted))
        guard case .paused = outcome else {
            Issue.record("horizontal scroll must pause, got \(outcome)")
            return
        }
        #expect(stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 100)
        #expect(try #require(stitcher.makeImage()).height == 100)
    }

    @Test
    func invalidFramePauses() {
        var stitcher = ScrollStitcher()
        let malformed = ScrollFrame(width: 4, height: 4, pixels: [UInt8](repeating: 0, count: 10))
        #expect(stitcher.ingest(malformed) == .paused(.invalidFrame))
        #expect(stitcher.isPaused)
        #expect(stitcher.stitchedHeight == 0)
        #expect(stitcher.makeImage() == nil)

        let valid = ScrollFrame(width: 4, height: 4, pixels: [UInt8](repeating: 255, count: 4 * 4 * 4))
        #expect(stitcher.ingest(valid) == .appended(stitchedHeight: 4))
        #expect(!stitcher.isPaused)

        let wrongSize = ScrollFrame(width: 5, height: 4, pixels: [UInt8](repeating: 0, count: 5 * 4 * 4))
        #expect(stitcher.ingest(wrongSize) == .paused(.invalidFrame))
        #expect(stitcher.stitchedHeight == 4)
    }

    // MARK: - Sticky header / footer

    @Test
    func stickyHeaderAndFooterAreKeptOnce() throws {
        let width = 48
        let height = 140
        let top = 12
        let bottom = 10
        let contentPerFrame = height - top - bottom
        let tallHeight = 500
        let contentTall = makeTallPixels(width: width, height: tallHeight, seed: 7)
        let header = makeTallPixels(width: width, height: top, seed: 101)
        let footer = makeTallPixels(width: width, height: bottom, seed: 202)
        let rowBytes = width * 4

        func makeStickyFrame(offset: Int) -> ScrollFrame {
            var pixels = [UInt8]()
            pixels.reserveCapacity(width * height * 4)
            pixels.append(contentsOf: header)
            let contentStart = (top + offset) * rowBytes
            let contentEnd = contentStart + contentPerFrame * rowBytes
            pixels.append(contentsOf: contentTall[contentStart..<contentEnd])
            pixels.append(contentsOf: footer)
            return ScrollFrame(width: width, height: height, pixels: pixels)
        }

        var stitcher = ScrollStitcher()
        #expect(stitcher.ingest(makeStickyFrame(offset: 0)) == .appended(stitchedHeight: height))
        #expect(stitcher.ingest(makeStickyFrame(offset: 30)) == .appended(stitchedHeight: height + 30))
        #expect(stitcher.ingest(makeStickyFrame(offset: 55)) == .appended(stitchedHeight: height + 55))
        #expect(stitcher.ingest(makeStickyFrame(offset: 80)) == .appended(stitchedHeight: height + 80))

        let totalScroll = 80
        let expectedContentHeight = contentPerFrame + totalScroll
        let expectedTotalHeight = top + expectedContentHeight + bottom
        #expect(stitcher.stitchedHeight == expectedTotalHeight)

        let image = try #require(stitcher.makeImage())
        #expect(image.width == width)
        #expect(image.height == expectedTotalHeight)

        var expected = [UInt8]()
        expected.reserveCapacity(expectedTotalHeight * rowBytes)
        expected.append(contentsOf: header)
        expected.append(contentsOf: contentTall[(top * rowBytes)..<((top + expectedContentHeight) * rowBytes)])
        expected.append(contentsOf: footer)
        #expect(framePixels(of: image) == expected)

        // 固定头尾不参与正文匹配：之后继续滚动仍然按正文位移追加。
        #expect(stitcher.ingest(makeStickyFrame(offset: 120)) == .appended(stitchedHeight: expectedTotalHeight + 40))
    }

    // MARK: - Height limit & reset

    @Test
    func maximumHeightStopsAndKeepsCurrentResult() throws {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher(maximumHeight: 180)
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0)) == .appended(stitchedHeight: 100))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 30)) == .appended(stitchedHeight: 130))
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 60)) == .appended(stitchedHeight: 160))

        let limited = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 90))
        #expect(limited == .limitReached)
        #expect(stitcher.stitchedHeight == 160)
        #expect(!stitcher.isPaused)

        // 达到上限后保持结果，不再追加。
        #expect(stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 120)) == .limitReached)
        #expect(stitcher.stitchedHeight == 160)
        let image = try #require(stitcher.makeImage())
        #expect(image.height == 160)
        #expect(framePixels(of: image) == expectedRows(width: width, pixels: tall, from: 0, count: 160))
    }

    @Test
    func resetClearsStateAndAllowsNewSession() throws {
        let width = 40
        let height = 100
        let tallHeight = 400
        let tall = makeTallPixels(width: width, height: tallHeight)

        var stitcher = ScrollStitcher()
        _ = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 0))
        _ = stitcher.ingest(makeFrame(width: width, height: height, tallPixels: tall, tallHeight: tallHeight, offset: 30))
        #expect(stitcher.stitchedHeight == 130)

        stitcher.reset()
        #expect(stitcher.stitchedHeight == 0)
        #expect(!stitcher.isPaused)
        #expect(stitcher.makeImage() == nil)

        let otherWidth = 24
        let otherHeight = 60
        let otherTall = makeTallPixels(width: otherWidth, height: 200, seed: 9)
        let first = makeFrame(width: otherWidth, height: otherHeight, tallPixels: otherTall, tallHeight: 200, offset: 0)
        #expect(stitcher.ingest(first) == .appended(stitchedHeight: otherHeight))
        #expect(stitcher.stitchedHeight == otherHeight)
        let image = try #require(stitcher.makeImage())
        #expect(image.width == otherWidth)
        #expect(image.height == otherHeight)
    }

    // MARK: - CGImage conversion

    @Test
    func cgImageRoundTripPreservesPixelsAndOrientation() throws {
        let width = 6
        let height = 4
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        for y in 0..<height {
            for x in 0..<width {
                let offset = (y * width + x) * 4
                pixels[offset] = UInt8(20 * y + x)
                pixels[offset + 1] = UInt8(200 - 30 * y + x)
                pixels[offset + 2] = UInt8(10 * x + y * 40)
                pixels[offset + 3] = 255
            }
        }

        let frame = ScrollFrame(width: width, height: height, pixels: pixels)
        let image = try #require(ScrollFrameConverter.makeImage(width: width, height: height, pixels: pixels))
        #expect(image.width == width)
        #expect(image.height == height)

        let converted = try #require(ScrollFrameConverter.makeFrame(from: image))
        #expect(converted == frame)

        // 第 0 行必须是顶行（红色），验证行顺序没有上下颠倒。
        var redTop = [UInt8](repeating: 0, count: 2 * 2 * 4)
        for offset in stride(from: 0, to: redTop.count, by: 4) {
            redTop[offset] = 255
            redTop[offset + 3] = 255
        }
        let redImage = try #require(ScrollFrameConverter.makeImage(width: 2, height: 2, pixels: redTop))
        let redFrame = try #require(ScrollFrameConverter.makeFrame(from: redImage))
        #expect(redFrame.pixels[0] == 255)
        #expect(redFrame.pixels[1] == 0)
        #expect(redFrame.pixels[2] == 0)
        #expect(redFrame.pixels[3] == 255)
    }

    @Test
    func cgImageConversionRejectsInvalidInput() {
        #expect(ScrollFrameConverter.makeImage(width: 0, height: 4, pixels: []) == nil)
        #expect(ScrollFrameConverter.makeImage(width: 4, height: 0, pixels: []) == nil)
        #expect(ScrollFrameConverter.makeImage(width: 4, height: 4, pixels: [UInt8](repeating: 0, count: 10)) == nil)
    }
}
