import CoreGraphics
import Darwin
import Foundation

/// 一帧待拼接的像素数据。
///
/// `pixels` 为 RGBA8（premultipliedLast）、sRGB、行优先、从上到下，每像素 4 字节。
struct ScrollFrame: Equatable {
    let width: Int
    let height: Int
    let pixels: [UInt8]
}

enum ScrollStitchPauseReason: Equatable {
    case invalidFrame
    case insufficientOverlap
    case unexpectedChange
}

enum ScrollStitchOutcome: Equatable {
    /// 与上一帧相同或位置没有变化，不修改画布。
    case unchanged
    /// 向画布顶部或底部加入了新内容。
    case appended(stitchedHeight: Int)
    /// 在已捕获区域内上下滚动（例如反复滚回看过的位置），画布不变但视口已更新。
    case moved(stitchedHeight: Int)
    case paused(ScrollStitchPauseReason)
    case limitReached
}

/// 滚动截图拼接引擎：支持手动向上/向下滚动，并保持长图覆盖访问过的最大范围。
///
/// 视口 `viewportTop` 记录上一帧正文顶部在当前画布正文中的行号：
/// - 向下滚动（内容上移，shift > 0）时视口下移，超出画布底部才追加新行；
/// - 向上滚动（内容下移，shift < 0）时视口上移，超出画布顶部才向顶部补入新行；
/// - 反复经过已捕获区域只移动视口，不重复追加；已捕获像素保持“先到先得”。
struct ScrollStitcher {
    static let defaultMaximumHeight = 16_384

    private static let signatureBinLimit = 16
    private static let rowGoodThreshold = 12.0
    private static let acceptGoodRatio = 0.6
    private static let acceptTrimmedError = 16.0
    private static let coarseSampleLimit = 12
    private static let fineSampleLimit = 48
    private static let coarseBinStride = 2
    private static let coarseCandidateLimit = 16
    private static let chunkRows = 64

    private struct Candidate {
        let shift: Int
        let trimmedError: Double
        let goodRatio: Double
        let cost: Double
    }

    /// 按块保存正文行，避免向上补内容时反复复制整张长图（最坏可达几十 MB）。
    private struct RowBuffer {
        let rowBytes: Int
        private var chunks: [[UInt8]] = []
        private(set) var height = 0

        init(rowBytes: Int) {
            self.rowBytes = max(1, rowBytes)
        }

        init(rowBytes: Int, pixels: [UInt8]) {
            self.rowBytes = max(1, rowBytes)
            let rowCount = pixels.count / self.rowBytes
            if rowCount > 0 {
                append(pixels[pixels.startIndex...], rowCount: rowCount)
            }
        }

        mutating func append(_ pixels: ArraySlice<UInt8>, rowCount: Int) {
            guard rowCount > 0 else { return }
            let newChunks = makeChunks(pixels, rowCount: rowCount)
            guard !newChunks.isEmpty else { return }
            chunks.append(contentsOf: newChunks)
            height += rowCount
        }

        mutating func prepend(_ pixels: ArraySlice<UInt8>, rowCount: Int) {
            guard rowCount > 0 else { return }
            let newChunks = makeChunks(pixels, rowCount: rowCount)
            guard !newChunks.isEmpty else { return }
            chunks.insert(contentsOf: newChunks, at: 0)
            height += rowCount
        }

        func flattened() -> [UInt8] {
            var result = [UInt8]()
            result.reserveCapacity(height * rowBytes)
            for chunk in chunks {
                result.append(contentsOf: chunk)
            }
            return result
        }

        private func makeChunks(_ pixels: ArraySlice<UInt8>, rowCount: Int) -> [[UInt8]] {
            let availableRows = pixels.count / rowBytes
            let rows = min(rowCount, availableRows)
            guard rows > 0 else { return [] }
            var result: [[UInt8]] = []
            var row = 0
            while row < rows {
                let take = min(ScrollStitcher.chunkRows, rows - row)
                let start = pixels.startIndex + row * rowBytes
                let end = start + take * rowBytes
                result.append(Array(pixels[start..<end]))
                row += take
            }
            return result
        }
    }

    private let maximumHeight: Int

    private var width = 0
    private var frameHeight = 0
    private var lastFrame: ScrollFrame?

    /// 已拼接的滚动正文（不含固定头部与固定尾部）。
    private var content = RowBuffer(rowBytes: 4)
    /// 上一帧正文顶部在当前正文画布中的行号。
    private var viewportTop = 0
    private var headerPixels: [UInt8] = []
    private var headerHeight = 0
    private var footerPixels: [UInt8] = []
    private var footerHeight = 0
    private var stickyResolved = false

    private var pauseReason: ScrollStitchPauseReason?
    private var limitReached = false

    init(maximumHeight: Int = ScrollStitcher.defaultMaximumHeight) {
        self.maximumHeight = max(1, maximumHeight)
    }

    var stitchedHeight: Int {
        guard lastFrame != nil else { return 0 }
        if !stickyResolved {
            return content.height
        }
        return headerHeight + content.height + footerHeight
    }

    var isPaused: Bool {
        pauseReason != nil
    }

    mutating func ingest(_ frame: ScrollFrame) -> ScrollStitchOutcome {
        if limitReached {
            return .limitReached
        }
        guard frame.width > 0,
              frame.height > 0,
              frame.pixels.count == frame.width * frame.height * 4 else {
            return pause(.invalidFrame)
        }

        guard let previous = lastFrame else {
            width = frame.width
            frameHeight = frame.height
            lastFrame = frame
            content = RowBuffer(rowBytes: frame.width * 4, pixels: frame.pixels)
            viewportTop = 0
            headerPixels = []
            headerHeight = 0
            footerPixels = []
            footerHeight = 0
            stickyResolved = false
            pauseReason = nil
            limitReached = false
            return .appended(stitchedHeight: frame.height)
        }

        guard frame.width == width, frame.height == frameHeight else {
            return pause(.invalidFrame)
        }

        if frame == previous {
            return .unchanged
        }

        let candidateBands = stickyBands(old: previous, new: frame)
        let topBand = stickyResolved ? headerHeight : candidateBands.top
        let bottomBand = stickyResolved ? footerHeight : candidateBands.bottom
        let contentHeightPerFrame = frameHeight - topBand - bottomBand
        guard contentHeightPerFrame > 0 else {
            return pause(.unexpectedChange)
        }

        let minOverlap = min(contentHeightPerFrame, max(4, min(48, contentHeightPerFrame / 4)))
        let maxShift = contentHeightPerFrame - minOverlap

        let columns = sampleColumns(width: width)
        let binCount = columns.count
        let oldSignatures = rowSignatures(
            frame: previous,
            startRow: topBand,
            rowCount: contentHeightPerFrame,
            columns: columns
        )
        let newSignatures = rowSignatures(
            frame: frame,
            startRow: topBand,
            rowCount: contentHeightPerFrame,
            columns: columns
        )

        // 粗搜索：较少采样行、隔列比较，覆盖全部候选位移（含 0 与反向）。
        var coarseCandidates: [Candidate] = []
        coarseCandidates.reserveCapacity(maxShift * 2 + 1)
        for shift in -maxShift...maxShift {
            if let candidate = alignment(
                shift: shift,
                contentHeight: contentHeightPerFrame,
                oldSignatures: oldSignatures,
                newSignatures: newSignatures,
                binCount: binCount,
                minimumOverlap: minOverlap,
                sampleLimit: Self.coarseSampleLimit,
                binStride: Self.coarseBinStride
            ) {
                coarseCandidates.append(candidate)
            }
        }
        coarseCandidates.sort { isBetter($0, $1) }

        // 细化：对粗搜索靠前候选及其邻域用全采样重新打分。
        var refineShifts = Set<Int>()
        refineShifts.insert(0)
        for candidate in coarseCandidates.prefix(Self.coarseCandidateLimit) {
            let lower = candidate.shift - 1
            let upper = candidate.shift + 1
            for shift in lower...upper where abs(shift) <= maxShift {
                refineShifts.insert(shift)
            }
        }

        var best: Candidate?
        for shift in refineShifts {
            guard let candidate = alignment(
                shift: shift,
                contentHeight: contentHeightPerFrame,
                oldSignatures: oldSignatures,
                newSignatures: newSignatures,
                binCount: binCount,
                minimumOverlap: minOverlap,
                sampleLimit: Self.fineSampleLimit,
                binStride: 1
            ) else { continue }
            if best == nil || isBetter(candidate, best!) {
                best = candidate
            }
        }

        if let best,
           best.goodRatio >= Self.acceptGoodRatio,
           best.trimmedError <= Self.acceptTrimmedError {
            if best.shift == 0 {
                return .unchanged
            }
            return applyMovement(
                frame: frame,
                previous: previous,
                shift: best.shift,
                topBand: topBand,
                bottomBand: bottomBand,
                contentHeightPerFrame: contentHeightPerFrame
            )
        }

        // 检查是否是位移过大导致重叠区不足：大位移但仍有少量区域能确认匹配。
        if maxShift + 1 < contentHeightPerFrame {
            for shift in (maxShift + 1)..<contentHeightPerFrame {
                let overlap = contentHeightPerFrame - shift
                guard overlap >= 2 else { continue }
                if let candidate = alignment(
                    shift: shift,
                    contentHeight: contentHeightPerFrame,
                    oldSignatures: oldSignatures,
                    newSignatures: newSignatures,
                    binCount: binCount,
                    minimumOverlap: overlap,
                    sampleLimit: min(overlap, 24),
                    binStride: 1
                ), candidate.goodRatio >= 0.8, candidate.trimmedError <= 12 {
                    return pause(.insufficientOverlap)
                }
            }
        }

        // 完全找不到相似条带视为画面突变；还有部分相似但置信度不足视为重叠校验失败。
        if let best, best.goodRatio < 0.25 {
            return pause(.unexpectedChange)
        }
        return pause(.insufficientOverlap)
    }

    mutating func reset() {
        width = 0
        frameHeight = 0
        lastFrame = nil
        content = RowBuffer(rowBytes: 4)
        viewportTop = 0
        headerPixels = []
        headerHeight = 0
        footerPixels = []
        footerHeight = 0
        stickyResolved = false
        pauseReason = nil
        limitReached = false
    }

    func makeImage() -> CGImage? {
        guard lastFrame != nil else { return nil }
        if !stickyResolved {
            return ScrollFrameConverter.makeImage(
                width: width,
                height: content.height,
                pixels: content.flattened()
            )
        }
        let contentPixels = content.flattened()
        let totalHeight = headerHeight + content.height + footerHeight
        guard totalHeight > 0 else { return nil }
        let rowBytes = width * 4
        var assembled = [UInt8]()
        assembled.reserveCapacity(totalHeight * rowBytes)
        if headerHeight > 0 {
            assembled.append(contentsOf: headerPixels)
        }
        assembled.append(contentsOf: contentPixels)
        if footerHeight > 0 {
            assembled.append(contentsOf: footerPixels)
        }
        guard assembled.count == totalHeight * rowBytes else { return nil }
        return ScrollFrameConverter.makeImage(
            width: width,
            height: totalHeight,
            pixels: assembled
        )
    }

    // MARK: - 状态变更

    private mutating func pause(_ reason: ScrollStitchPauseReason) -> ScrollStitchOutcome {
        pauseReason = reason
        return .paused(reason)
    }

    /// 应用有符号位移：正值向下滚动（视口下移、底部补行），负值向上滚动（视口上移、顶部补行）。
    private mutating func applyMovement(
        frame: ScrollFrame,
        previous: ScrollFrame,
        shift: Int,
        topBand: Int,
        bottomBand: Int,
        contentHeightPerFrame: Int
    ) -> ScrollStitchOutcome {
        let wasResolved = stickyResolved
        let baseContentHeight = wasResolved ? content.height : contentHeightPerFrame
        let baseViewportTop = wasResolved ? viewportTop : 0
        let newViewportTop = baseViewportTop + shift
        let prependCount = max(0, -newViewportTop)
        let appendCount = max(0, newViewportTop + contentHeightPerFrame - baseContentHeight)
        let newContentHeight = baseContentHeight + prependCount + appendCount
        let totalHeight = (wasResolved ? headerHeight : topBand)
            + newContentHeight
            + (wasResolved ? footerHeight : bottomBand)
        if totalHeight > maximumHeight {
            limitReached = true
            pauseReason = nil
            return .limitReached
        }

        if !wasResolved {
            stickyResolved = true
            headerHeight = topBand
            footerHeight = bottomBand
            headerPixels = rows(of: previous, from: 0, count: topBand)
            footerPixels = rows(of: frame, from: frameHeight - bottomBand, count: bottomBand)
            content = RowBuffer(
                rowBytes: width * 4,
                pixels: rows(of: previous, from: topBand, count: contentHeightPerFrame)
            )
            viewportTop = 0
        } else if footerHeight > 0 {
            footerPixels = rows(of: frame, from: frameHeight - footerHeight, count: footerHeight)
        }

        if prependCount > 0 {
            let slice = frameContentRows(
                of: frame,
                topBand: topBand,
                start: 0,
                count: prependCount
            )
            content.prepend(slice, rowCount: prependCount)
            viewportTop = newViewportTop + prependCount
        } else if appendCount > 0 {
            let start = contentHeightPerFrame - appendCount
            let slice = frameContentRows(
                of: frame,
                topBand: topBand,
                start: start,
                count: appendCount
            )
            content.append(slice, rowCount: appendCount)
            viewportTop = newViewportTop
        } else {
            viewportTop = newViewportTop
        }

        lastFrame = frame
        pauseReason = nil
        let extended = prependCount > 0 || appendCount > 0
        return extended
            ? .appended(stitchedHeight: stitchedHeight)
            : .moved(stitchedHeight: stitchedHeight)
    }

    // MARK: - Sticky 条带检测

    /// 返回 (顶部固定条带高度, 底部固定条带高度)。
    private func stickyBands(old: ScrollFrame, new: ScrollFrame) -> (top: Int, bottom: Int) {
        let rowBytes = width * 4
        let maximumEach = max(1, frameHeight / 3)
        var top = 0
        var bottom = 0

        old.pixels.withUnsafeBufferPointer { oldBuffer in
            new.pixels.withUnsafeBufferPointer { newBuffer in
                guard let oldBase = oldBuffer.baseAddress,
                      let newBase = newBuffer.baseAddress else { return }

                while top < maximumEach {
                    let offset = top * rowBytes
                    if memcmp(oldBase + offset, newBase + offset, rowBytes) != 0 {
                        break
                    }
                    top += 1
                }

                while bottom < maximumEach {
                    let row = frameHeight - 1 - bottom
                    let offset = row * rowBytes
                    if memcmp(oldBase + offset, newBase + offset, rowBytes) != 0 {
                        break
                    }
                    bottom += 1
                }
            }
        }

        // 固定头尾合计不超过半帧，给正文留出足够重叠区。
        let maximumCombined = frameHeight / 2
        if top > maximumCombined {
            top = maximumCombined
            bottom = 0
        } else if top + bottom > maximumCombined {
            bottom = max(0, maximumCombined - top)
        }
        return (top, bottom)
    }

    // MARK: - 行签名与位移匹配

    private func sampleColumns(width: Int) -> [Int] {
        let leftInset = width >= 64 ? width / 64 : 0
        let rightInset = width >= 64 ? max(4, min(32, width / 20)) : 0
        let usableWidth = max(1, width - leftInset - rightInset)
        let binCount = min(Self.signatureBinLimit, usableWidth)
        var columns: [Int] = []
        columns.reserveCapacity(binCount)
        for index in 0..<binCount {
            let offset = (index * usableWidth + usableWidth / 2) / binCount
            let x = leftInset + min(usableWidth - 1, offset)
            columns.append(x)
        }
        return columns
    }

    private func rowSignatures(
        frame: ScrollFrame,
        startRow: Int,
        rowCount: Int,
        columns: [Int]
    ) -> [UInt8] {
        let binCount = columns.count
        var signatures = [UInt8](repeating: 0, count: rowCount * binCount)
        guard rowCount > 0, binCount > 0 else { return signatures }
        let rowBytes = frame.width * 4
        let frameWidth = frame.width
        frame.pixels.withUnsafeBufferPointer { buffer in
            guard let base = buffer.baseAddress else { return }
            for rowIndex in 0..<rowCount {
                let rowBase = base + (startRow + rowIndex) * rowBytes
                let sigBase = rowIndex * binCount
                for bin in 0..<binCount {
                    let pixelOffset = columns[bin] * 4
                    if columns[bin] < 0 || columns[bin] >= frameWidth { continue }
                    let r = Int(rowBase[pixelOffset])
                    let g = Int(rowBase[pixelOffset + 1])
                    let b = Int(rowBase[pixelOffset + 2])
                    signatures[sigBase + bin] = UInt8((r * 77 + g * 150 + b * 29) >> 8)
                }
            }
        }
        return signatures
    }

    private func alignment(
        shift: Int,
        contentHeight: Int,
        oldSignatures: [UInt8],
        newSignatures: [UInt8],
        binCount: Int,
        minimumOverlap: Int,
        sampleLimit: Int,
        binStride: Int
    ) -> Candidate? {
        let overlap = contentHeight - abs(shift)
        guard overlap >= minimumOverlap, overlap > 0, binCount > 0 else { return nil }

        let start = max(0, -shift)
        let sampleCount = min(overlap, sampleLimit)
        guard sampleCount > 0 else { return nil }

        let usedBins = (binCount + binStride - 1) / binStride
        var errors: [Double] = []
        errors.reserveCapacity(sampleCount)

        newSignatures.withUnsafeBufferPointer { newBuffer in
            oldSignatures.withUnsafeBufferPointer { oldBuffer in
                guard let newBase = newBuffer.baseAddress,
                      let oldBase = oldBuffer.baseAddress else { return }
                for index in 0..<sampleCount {
                    let row = start + (index * overlap) / sampleCount
                    let oldRow = row + shift
                    let newBaseOffset = row * binCount
                    let oldBaseOffset = oldRow * binCount
                    var sum = 0
                    var bin = 0
                    while bin < binCount {
                        let newValue = Int(newBase[newBaseOffset + bin])
                        let oldValue = Int(oldBase[oldBaseOffset + bin])
                        sum += abs(newValue - oldValue)
                        bin += binStride
                    }
                    errors.append(Double(sum) / Double(usedBins))
                }
            }
        }

        guard !errors.isEmpty else { return nil }
        errors.sort()

        let keptCount = max(1, (errors.count * 3) / 4)
        var trimmedSum = 0.0
        for index in 0..<keptCount {
            trimmedSum += errors[index]
        }
        let trimmedError = trimmedSum / Double(keptCount)

        var goodCount = 0
        for error in errors where error <= Self.rowGoodThreshold {
            goodCount += 1
        }
        let goodRatio = Double(goodCount) / Double(errors.count)
        let cost = trimmedError + 60.0 * (1.0 - goodRatio) + Double(abs(shift)) * 0.000_001

        return Candidate(
            shift: shift,
            trimmedError: trimmedError,
            goodRatio: goodRatio,
            cost: cost
        )
    }

    private func isBetter(_ a: Candidate, _ b: Candidate) -> Bool {
        if a.cost != b.cost { return a.cost < b.cost }
        if abs(a.shift) != abs(b.shift) { return abs(a.shift) < abs(b.shift) }
        return a.shift > b.shift
    }

    // MARK: - 像素切片

    private func rows(of frame: ScrollFrame, from startRow: Int, count: Int) -> [UInt8] {
        guard count > 0 else { return [] }
        let rowBytes = frame.width * 4
        let start = startRow * rowBytes
        let end = start + count * rowBytes
        guard start >= 0, end <= frame.pixels.count else { return [] }
        return Array(frame.pixels[start..<end])
    }

    private func frameContentRows(
        of frame: ScrollFrame,
        topBand: Int,
        start: Int,
        count: Int
    ) -> ArraySlice<UInt8> {
        guard count > 0 else { return frame.pixels[0..<0] }
        let rowBytes = width * 4
        let startOffset = (topBand + start) * rowBytes
        let endOffset = startOffset + count * rowBytes
        guard topBand >= 0, start >= 0, endOffset <= frame.pixels.count else {
            return frame.pixels[0..<0]
        }
        return frame.pixels[startOffset..<endOffset]
    }
}

enum ScrollFrameConverter {
    static func makeFrame(from image: CGImage) -> ScrollFrame? {
        let width = image.width
        let height = image.height
        guard width > 0, height > 0 else { return nil }
        guard let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        let byteCount = width * height * 4
        var pixels = [UInt8](repeating: 0, count: byteCount)
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue

        let drew = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let context = CGContext(
                data: buffer.baseAddress,
                width: width,
                height: height,
                bitsPerComponent: 8,
                bytesPerRow: width * 4,
                space: colorSpace,
                bitmapInfo: bitmapInfo
            ) else { return false }
            context.interpolationQuality = .none
            context.clear(CGRect(x: 0, y: 0, width: width, height: height))
            context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
            return true
        }
        guard drew else { return nil }
        return ScrollFrame(width: width, height: height, pixels: pixels)
    }

    static func makeImage(width: Int, height: Int, pixels: [UInt8]) -> CGImage? {
        guard width > 0, height > 0, pixels.count == width * height * 4 else { return nil }
        guard let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        let data = Data(pixels) as CFData
        guard let provider = CGDataProvider(data: data) else { return nil }
        let bitmapInfo = CGBitmapInfo(
            rawValue: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        )
        return CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        )
    }
}
